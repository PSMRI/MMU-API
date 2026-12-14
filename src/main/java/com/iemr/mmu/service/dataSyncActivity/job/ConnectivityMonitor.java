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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.iemr.mmu.service.benid.BenIdAutoTopUpService;
import com.iemr.mmu.service.benid.CentralAuthService;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * Knows whether the central server can be reached, and starts the upload by itself when it can and something is
 * waiting (sync.auto.enabled). Runs only where the laptop keeps a central connection (CentralAuthService).
 *
 * - the laptop comes online: an upload starts after a random wait of up to sync.auto.startJitterMs, so laptops
 *   that reach internet together do not all start at once; the BenID pool is topped up too
 * - it stays online: every sync.check.intervalMs, if something is waiting
 * - a run did not go through: the next automatic start waits 5, 15, 30, then 60 minutes (plus or minus 20 %);
 *   a run that goes through, or a run a user starts, clears the wait
 *
 * A user can always start a run; none of this applies to the Sync now button.
 */
@Service
public class ConnectivityMonitor {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	@Autowired
	private CentralAuthService centralAuthService;

	@Autowired
	private SyncJobService syncJobService;

	@Autowired
	private PendingCounter pendingCounter;

	@Autowired
	private CentralHttp centralHttp;

	@Autowired
	private BenIdAutoTopUpService benIdAutoTopUpService;

	@Value("${sync.auto.enabled:${sync.autoUpload.enabled:false}}")
	private boolean autoEnabled;

	// any address on the central MMU-API; an HTTP answer of any kind means central is reachable
	@Value("${dataSyncUploadUrl:}")
	private String probeUrl;

	@Value("${sync.probe.timeoutMs:5000}")
	private int probeTimeoutMs;

	@Value("${sync.check.intervalMs:900000}")
	private long checkIntervalMs;

	@Value("${sync.auto.startJitterMs:120000}")
	private long startJitterMs;

	// wait after the 1st, 2nd, 3rd and later run that did not go through (5, 15, 30, 60 minutes)
	@Value("${sync.auto.retryDelaysMs:300000,900000,1800000,3600000}")
	private long[] retryDelaysMs;

	private volatile Boolean online;
	private volatile long lastOnlineAt;
	private volatile long lastCheckAt;
	private volatile long startAt;
	private volatile SyncRun.Trigger startTrigger;
	private final AtomicInteger failureCount = new AtomicInteger();
	private volatile long nextAttemptAt;

	// own thread: the probe waits on the network and the pending check reads every upload table
	private final ExecutorService background = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "sync-monitor");
		t.setDaemon(true);
		return t;
	});

	@PostConstruct
	public void init() {
		syncJobService.addRunListener(this::onRunFinished);
	}

	@PreDestroy
	public void shutdown() {
		background.shutdownNow();
	}

	public boolean isAutoEnabled() {
		return autoEnabled && centralAuthService.isEnabled();
	}

	@Scheduled(initialDelayString = "${sync.probe.initialDelayMs:60000}", fixedDelayString = "${sync.probe.intervalMs:60000}")
	public void scheduledProbe() {
		if (centralAuthService.isEnabled() && !probeUrl.isEmpty())
			background.submit(() -> probe(System.currentTimeMillis()));
	}

	/** After a login that has just connected the laptop to central: start without waiting for the next check. */
	public void afterLogin() {
		if (isAutoEnabled())
			background.submit(() -> tryStart(SyncRun.Trigger.LOGIN, System.currentTimeMillis()));
	}

	void probe(long now) {
		boolean reachable = centralHttp.isReachable(probeUrl, probeTimeoutMs);
		boolean cameOnline = reachable && !Boolean.TRUE.equals(online);
		online = reachable;
		if (reachable)
			lastOnlineAt = now;
		if (!isAutoEnabled())
			return;
		if (!reachable) {
			startAt = 0;
			return;
		}
		if (cameOnline) {
			logger.info("Central server is reachable");
			benIdAutoTopUpService.triggerNow();
			startAt = now + (startJitterMs <= 0 ? 0 : ThreadLocalRandom.current().nextLong(startJitterMs + 1));
			startTrigger = SyncRun.Trigger.ONLINE;
		} else if (startAt == 0 && now - lastCheckAt >= checkIntervalMs) {
			startAt = now;
			startTrigger = SyncRun.Trigger.SCHEDULE;
		}
		if (startAt > 0 && now >= startAt) {
			startAt = 0;
			tryStart(startTrigger, now);
		}
	}

	void tryStart(SyncRun.Trigger trigger, long now) {
		lastCheckAt = now;
		if (now < nextAttemptAt || syncJobService.isRunning() || !centralAuthService.hasToken())
			return;
		try {
			if (!pendingCounter.anythingPending())
				return;
			syncJobService.start(SyncRun.Scope.UPLOAD, trigger, null, null, null);
		} catch (Exception e) {
			// no run was created, so no run will end and report back: wait here before the next start
			logger.warn("Automatic sync not started: {}", e.getMessage());
			waitBeforeNextStart();
		}
	}

	void onRunFinished(SyncRun run) {
		if (run.getScope() != SyncRun.Scope.UPLOAD)
			return;
		boolean wentThrough = run.getOutcome() == SyncRun.Outcome.SUCCESS
				|| run.getOutcome() == SyncRun.Outcome.PARTIAL;
		if (wentThrough || run.getTrigger() == SyncRun.Trigger.MANUAL) {
			failureCount.set(0);
			nextAttemptAt = 0;
			return;
		}
		if (run.getOutcome() == SyncRun.Outcome.CANCELLED)
			return;
		waitBeforeNextStart();
	}

	private void waitBeforeNextStart() {
		long base = retryDelaysMs[Math.min(failureCount.get(), retryDelaysMs.length - 1)];
		// +/-20% so that many laptops do not all retry at the same moment after an outage
		long delay = base <= 0 ? 0 : (long) (base * ThreadLocalRandom.current().nextDouble(0.8, 1.2));
		int attempt = failureCount.incrementAndGet();
		nextAttemptAt = System.currentTimeMillis() + delay;
		logger.info("Automatic sync waits {} s before the next start (attempt {} did not go through)", delay / 1000,
				attempt);
	}

	public JSONObject status() {
		JSONObject s = new JSONObject();
		s.put("enabled", isAutoEnabled());
		s.put("online", online == null ? JSONObject.NULL : online);
		s.put("lastOnlineAt", lastOnlineAt);
		long next = Math.max(nextAttemptAt, lastCheckAt == 0 ? 0 : lastCheckAt + checkIntervalMs);
		s.put("nextCheckAt", isAutoEnabled() ? next : 0);
		s.put("waitingAfterFailure", nextAttemptAt > System.currentTimeMillis());
		return s;
	}
}
