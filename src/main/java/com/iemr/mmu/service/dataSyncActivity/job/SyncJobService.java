/*
* AMRIT – Accessible Medical Records via Integrated Technologies
* Integrated EHR (Electronic Health Records) Solution
*
* Copyright (C) "Piramal Swasthya Management and Research Institute"
*
* This file is part of AMRIT.
*
* This program is free software: you can redistribute it and/or modify
* it under the terms of the GNU General Public License as published by
* the Free Software Foundation, either version 3 of the License, or
* (at your option) any later version.
*
* This program is distributed in the hope that it will be useful,
* but WITHOUT ANY WARRANTY; without even the implied warranty of
* MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
* GNU General Public License for more details.
*
* You should have received a copy of the GNU General Public License
* along with this program.  If not, see https://www.gnu.org/licenses/.
*/
package com.iemr.mmu.service.dataSyncActivity.job;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.iemr.mmu.data.syncActivity_syncLayer.TempVan;
import com.iemr.mmu.repo.syncActivity_syncLayer.TempVanRepo;
import com.iemr.mmu.service.benid.BenIdAutoTopUpService;
import com.iemr.mmu.service.benid.CentralAuthService;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * Runs data sync as a background job. Every way of starting a sync (the Sync now button, the old upload
 * endpoint, the automatic triggers) goes through {@link #start}, and only one run is active at a time: two
 * uploads running together read the same rows and central stores each of them twice.
 *
 * A run plans all its steps first, so every section has a total, then runs them in order on this service's own
 * thread. Progress is kept in memory for the status call and written to the run history as it happens.
 */
@Service
public class SyncJobService {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	@Autowired
	private SyncRunStore store;

	@Autowired
	private CentralAuthService centralAuthService;

	@Autowired
	private PendingCounter pendingCounter;

	@Autowired
	private TempVanRepo tempVanRepo;

	@Autowired
	private BenIdAutoTopUpService benIdAutoTopUpService;

	@Autowired
	private DocumentUploadStep documentUploadStep;

	@Autowired
	private RecordUploadStep recordUploadStep;

	@Autowired
	private CentralDownloadSteps centralDownloadSteps;

	@Value("${sync.history.days:30}")
	private int historyDays;

	// a van without a stored central connection sets this to have its edited rows uploaded again
	@Value("${sync.editResync.enabled:false}")
	private boolean editResyncEnabled;

	private volatile SyncRun activeRun;
	private volatile SyncContext activeContext;
	private volatile Future<?> activeFuture;
	private volatile SyncRun lastRun;
	// when each section last sent something; read again after a run has finished
	private volatile Map<String, Long> lastSent;
	private final List<Consumer<SyncRun>> runListeners = new CopyOnWriteArrayList<>();

	// own thread: a long upload must not hold a request thread or the shared scheduler thread
	private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "sync-job");
		t.setDaemon(true);
		return t;
	});

	@PostConstruct
	public void init() {
		store.closeStaleRuns();
		store.trim(historyDays);
		// a server that keeps a central connection is a van
		if (centralAuthService.isEnabled() || editResyncEnabled)
			store.enableEditResync();
	}

	@PreDestroy
	public void shutdown() {
		SyncContext ctx = activeContext;
		if (ctx != null)
			ctx.cancel();
		worker.shutdownNow();
	}

	/** The listener is called on the job thread after every run, when the run is closed. */
	public void addRunListener(Consumer<SyncRun> listener) {
		runListeners.add(listener);
	}

	/** The steps of a scope, in the order they run. */
	List<SyncStep> stepsFor(SyncRun.Scope scope) {
		List<SyncStep> steps = new ArrayList<>();
		if (scope == SyncRun.Scope.UPLOAD) {
			// documents first: a stored document gets its location written on its row, which then goes up with the records
			steps.add(documentUploadStep);
			steps.add(recordUploadStep);
		} else {
			steps.add(centralDownloadSteps.forScope(scope));
		}
		return steps;
	}

	public boolean isRunning() {
		SyncRun run = activeRun;
		return run != null && run.isRunning();
	}

	/**
	 * Starts a run in the background, or returns the run that is already active.
	 *
	 * @param vanID     used when the laptop has no stored central connection; with one, the connection's van is used
	 * @param serverKey central session key of a Data Sync login, used when there is no stored central connection
	 * @throws SyncNotConnectedException there is neither a stored central connection nor a serverKey
	 */
	public synchronized SyncRun start(SyncRun.Scope scope, SyncRun.Trigger trigger, String user, Integer vanID,
			String serverKey) throws SyncNotConnectedException {
		SyncRun running = activeRun;
		if (running != null && running.isRunning())
			return running;

		boolean stored = centralAuthService.isEnabled() && centralAuthService.hasToken();
		if (!stored && (serverKey == null || serverKey.isBlank()))
			throw new SyncNotConnectedException();
		if (centralAuthService.isEnabled())
			vanID = centralAuthService.getVanID();
		if (vanID == null)
			vanID = theVanOfThisServer();
		if (vanID == null)
			throw new IllegalArgumentException("vanID is missing");
		if (user == null || user.isBlank())
			user = centralAuthService.getConnectedUser();
		if (user == null || user.isBlank())
			user = "auto-sync";

		SyncRun run = new SyncRun(scope, trigger, user, System.currentTimeMillis());
		store.insertRun(run);
		SyncContext ctx = new SyncContext(run, store, vanID, user,
				stored ? centralAuthService::getCentralSessionKey : null);
		if (!stored)
			ctx.setSessionKey(serverKey);
		activeRun = run;
		activeContext = ctx;
		activeFuture = worker.submit(() -> execute(ctx));
		logger.info("Sync run {} started: scope {}, trigger {}, user {}, vanID {}", run.getId(), scope, trigger,
				user, vanID);
		return run;
	}

	/** A van server holds exactly one van in its local van table; a caller that names none means that one. */
	private Integer theVanOfThisServer() {
		try {
			List<TempVan> vans = tempVanRepo.getVanID();
			return vans != null && vans.size() == 1 ? vans.get(0).getVanID() : null;
		} catch (Exception e) {
			logger.warn("Van of this server not read: {}", e.getMessage());
			return null;
		}
	}

	// how long the answer to "is this server a van" is kept; the van row can be added while the server runs
	static final long VAN_CHECK_KEEP_MS = 300_000;
	private volatile Boolean van;
	private volatile long vanCheckedAt;

	/**
	 * True on a van or camp laptop: a server that keeps a central connection, or one that names exactly one van
	 * as its own. A central server does neither. Nothing waits for upload on a central server, so its rows are
	 * not counted there.
	 */
	public boolean isVan() {
		Boolean known = van;
		if (known != null && System.currentTimeMillis() - vanCheckedAt < VAN_CHECK_KEEP_MS)
			return known;
		boolean answer = centralAuthService.isEnabled() || theVanOfThisServer() != null;
		van = answer;
		vanCheckedAt = System.currentTimeMillis();
		return answer;
	}

	private JSONObject pendingHere() {
		return isVan() ? pendingCounter.summary()
				: new JSONObject().put("records", 0).put("documents", 0).put("needsAttention", 0);
	}

	/** Starts a run and waits for it. Throws SyncAlreadyRunningException when another run is active. */
	public SyncRun startAndWait(SyncRun.Scope scope, SyncRun.Trigger trigger, String user, Integer vanID,
			String serverKey) throws SyncNotConnectedException, SyncAlreadyRunningException, InterruptedException {
		SyncRun run;
		Future<?> future;
		synchronized (this) {
			if (isRunning())
				throw new SyncAlreadyRunningException();
			run = start(scope, trigger, user, vanID, serverKey);
			future = activeFuture;
		}
		try {
			future.get();
		} catch (java.util.concurrent.ExecutionException e) {
			logger.warn("Sync run {} ended with an error: {}", run.getId(), e.getMessage());
		}
		return run;
	}

	/**
	 * Asks the active upload to stop after the batch it is sending. A download from central cannot be stopped
	 * part-way (its tables would be left half refreshed), so it is left to finish and false is returned.
	 */
	public boolean cancel() {
		SyncContext ctx = activeContext;
		if (ctx == null || !ctx.getRun().isRunning() || ctx.getRun().getScope() != SyncRun.Scope.UPLOAD)
			return false;
		ctx.cancel();
		return true;
	}

	void execute(SyncContext ctx) {
		SyncRun run = ctx.getRun();
		try {
			if (ctx.getSessionKey() == null) {
				String key;
				try {
					key = centralAuthService.getCentralSessionKey();
				} catch (Exception e) {
					throw new SyncInterruptedException(CentralHttp.NO_CONNECTION);
				}
				if (key == null)
					throw new SyncInterruptedException(CentralHttp.LOGIN_AGAIN, true);
				ctx.setSessionKey(key);
			}
			List<SyncStep> steps = stepsFor(run.getScope());
			for (SyncStep step : steps)
				step.plan(ctx);
			store.updateRun(run);
			for (SyncStep step : steps) {
				ctx.checkCancelled();
				ctx.step(step.name());
				step.run(ctx);
			}
			run.setOutcome(hasProblems(run) ? SyncRun.Outcome.PARTIAL : SyncRun.Outcome.SUCCESS);
			if (run.getScope() == SyncRun.Scope.UPLOAD)
				// central was reachable just now: top up the BenID pool if it is low (on its own thread)
				benIdAutoTopUpService.triggerNow();
		} catch (SyncInterruptedException e) {
			run.setOutcome(SyncRun.Outcome.INTERRUPTED);
			run.setMessage(e.getMessage());
			logger.warn("Sync run {} interrupted: {}", run.getId(), e.getMessage());
		} catch (SyncCancelledException e) {
			run.setOutcome(SyncRun.Outcome.CANCELLED);
			run.setMessage(e.getMessage());
			logger.info("Sync run {} stopped on request", run.getId());
		} catch (Exception e) {
			run.setOutcome(SyncRun.Outcome.FAILED);
			run.setMessage(e.getMessage());
			logger.error("Sync run {} failed: {}", run.getId(), e.getMessage(), e);
		} finally {
			long now = System.currentTimeMillis();
			for (SyncRun.Item item : run.getItems()) {
				// an item cut off part-way is waiting again
				if (item.getStatus() == SyncRun.ItemStatus.RUNNING) {
					item.setStatus(SyncRun.ItemStatus.PENDING);
					store.updateItem(item);
				}
			}
			run.setFinishedAt(now);
			store.updateRun(run);
			pendingCounter.invalidate();
			lastSent = null;
			lastRun = run;
			synchronized (this) {
				// the outcome is set before this point, so the next run may already have been started
				if (activeRun == run) {
					activeContext = null;
					activeRun = null;
				}
			}
			for (Consumer<SyncRun> listener : runListeners) {
				try {
					listener.accept(run);
				} catch (Exception e) {
					logger.warn("Sync run listener failed: {}", e.getMessage());
				}
			}
			logger.info("Sync run {} finished: {} ({} of {} done, {} not accepted)", run.getId(), run.getOutcome(),
					run.getDone(), run.getTotal(), run.getRejected());
		}
	}

	private static boolean hasProblems(SyncRun run) {
		for (SyncRun.Item item : run.getItems())
			if (item.getStatus() == SyncRun.ItemStatus.FAILED || item.getStatus() == SyncRun.ItemStatus.PARTIAL)
				return true;
		return false;
	}

	/** The last finished run: from memory, or from the history after a restart. */
	public SyncRun getLastRun() {
		SyncRun last = lastRun;
		if (last != null)
			return last;
		List<SyncRun> recent = store.recentRuns(1);
		return recent.isEmpty() || recent.get(0).isRunning() ? null : recent.get(0);
	}

	public JSONObject status() {
		JSONObject s = new JSONObject();
		JSONObject connection = new JSONObject();
		connection.put("enabled", centralAuthService.isEnabled());
		connection.put("state", centralAuthService.getState().name());
		String user = centralAuthService.getConnectedUser();
		connection.put("user", user == null ? JSONObject.NULL : user);
		String error = centralAuthService.getLastError();
		connection.put("lastError", error == null ? JSONObject.NULL : error);
		s.put("connection", connection);
		s.put("van", isVan());
		s.put("pending", pendingHere());
		try {
			s.put("benId", benIdAutoTopUpService.status());
		} catch (Exception e) {
			logger.debug("BenID status not available: {}", e.getMessage());
		}
		SyncRun run = activeRun;
		s.put("run", run == null ? JSONObject.NULL : withLastSent(run.toJson()));
		SyncRun last = getLastRun();
		s.put("lastRun", last == null ? JSONObject.NULL : withLastSent(last.toJson()));
		return s;
	}

	/** Adds to every section of the run when it last sent something: lastSentAt, null when not known. */
	private JSONObject withLastSent(JSONObject run) {
		Map<String, Long> times = lastSent;
		if (times == null) {
			times = store.lastSentBySection();
			lastSent = times;
		}
		JSONArray sections = run.optJSONArray("sections");
		for (int n = 0; sections != null && n < sections.length(); n++) {
			JSONObject section = sections.getJSONObject(n);
			Long at = times.get(SyncRunStore.sectionKey(section.optString("step"),
					section.isNull("name") ? null : section.getString("name")));
			section.put("lastSentAt", at == null ? JSONObject.NULL : at);
		}
		return run;
	}

	/** Small status for the header indicator. */
	public JSONObject summary() {
		JSONObject s = new JSONObject();
		SyncRun run = activeRun;
		s.put("running", run != null && run.isRunning());
		if (run != null) {
			s.put("total", run.getTotal());
			s.put("done", run.getDone());
		}
		s.put("van", isVan());
		JSONObject pending = pendingHere();
		s.put("pendingRecords", pending.optLong("records"));
		s.put("pendingDocuments", pending.optLong("documents"));
		s.put("needsAttention", pending.optLong("needsAttention"));
		s.put("connection", centralAuthService.getState().name());
		SyncRun last = getLastRun();
		s.put("lastOutcome", last == null ? JSONObject.NULL : last.getOutcome().name());
		s.put("lastFinishedAt", last == null ? 0 : last.getFinishedAt());
		return s;
	}

	public JSONArray history(int limit) {
		JSONArray runs = new JSONArray();
		for (SyncRun run : store.recentRuns(limit))
			runs.put(run.toSummaryJson());
		return runs;
	}

	public JSONObject run(long id) {
		SyncRun active = activeRun;
		if (active != null && active.getId() == id)
			return active.toJson();
		SyncRun run = store.findRun(id);
		return run == null ? null : run.toJson();
	}
}
