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

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;

import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncActivity.DownSyncDataFromServerImpl;
import com.iemr.mmu.service.dataSyncActivity.DownloadDataFromServerImpl;
import com.iemr.mmu.service.dataSyncActivity.DownloadDataFromServerTransactionalImpl;
import com.iemr.mmu.service.nikshay.NikshaySyncStatusService;

/**
 * What a van gets from the central server when a user asks for it: the Ni-kshay failed list, inventory issued
 * to the van's store, the masters, and the down-sync. Each one is a sync run of its own scope, so it runs in the
 * background, never together with an upload, and is kept in the run history.
 *
 * The download code itself is unchanged. It is called from here and its own counters are copied into the run
 * while it works.
 */
@Service
public class CentralDownloadSteps {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	static final long POLL_MS = 2000L;

	// every call of the download has its own timeout; this is the limit for the whole of it, so that a download
	// that stops moving does not hold the sync job for ever
	static final long MASTERS_MAX_WAIT_MS = 60 * 60_000L;

	@Autowired
	private NikshaySyncStatusService nikshaySyncStatusService;

	@Autowired
	private DownloadDataFromServerTransactionalImpl inventoryDownload;

	@Autowired
	private DownloadDataFromServerImpl mastersDownload;

	@Autowired
	private DownSyncDataFromServerImpl downSync;

	@Autowired
	private DataSyncRepository dataSyncRepository;

	public SyncStep forScope(SyncRun.Scope scope) {
		switch (scope) {
		case NIKSHAY_FAILED:
			return new Step(SyncRun.STEP_NIKSHAY_FAILED, "Ni-kshay failed list", this::nikshayFailedList);
		case INVENTORY:
			return new Step(SyncRun.STEP_INVENTORY, "Inventory download", this::inventory);
		case MASTERS:
			return new Step(SyncRun.STEP_MASTERS, "Masters download", this::masters);
		case DOWNSYNC:
			return new Step(SyncRun.STEP_DOWNSYNC, "Down sync from central", this::downSync);
		default:
			throw new IllegalArgumentException("Not a download scope: " + scope);
		}
	}

	private interface Work {
		void run(SyncContext ctx, SyncRun.Item item) throws Exception;
	}

	private class Step implements SyncStep {
		private final String name;
		private final String title;
		private final Work work;

		Step(String name, String title, Work work) {
			this.name = name;
			this.title = title;
			this.work = work;
		}

		@Override
		public String name() {
			return name;
		}

		@Override
		public void plan(SyncContext ctx) {
			ctx.setPlan(name, ctx.addItem(name, null, title, null, null, 0));
		}

		@Override
		public void run(SyncContext ctx) throws Exception {
			SyncRun.Item item = (SyncRun.Item) ctx.getPlan(name);
			ctx.started(item);
			try {
				work.run(ctx, item);
			} catch (Exception e) {
				if (isNoConnection(e))
					throw new SyncInterruptedException(CentralHttp.NO_CONNECTION);
				ctx.finished(item, SyncRun.ItemStatus.FAILED, e.getMessage());
				return;
			}
			if (item.getFinishedAt() == 0)
				ctx.finished(item, item.getRejected() == 0 ? SyncRun.ItemStatus.DONE
						: item.getAccepted() > 0 ? SyncRun.ItemStatus.PARTIAL : SyncRun.ItemStatus.FAILED, null);
		}
	}

	static boolean isNoConnection(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause())
			if (t instanceof ResourceAccessException || t instanceof java.net.ConnectException
					|| t instanceof java.net.SocketTimeoutException || t instanceof java.net.UnknownHostException)
				return true;
		return false;
	}

	/** Runs the call on its own thread and reports progress from this thread until it ends. */
	private <T> T await(Callable<T> call, Runnable progress) throws Exception {
		CompletableFuture<T> future = new CompletableFuture<>();
		Thread thread = new Thread(() -> {
			try {
				future.complete(call.call());
			} catch (Throwable e) {
				future.completeExceptionally(e);
			}
		}, "sync-download");
		thread.setDaemon(true);
		thread.start();
		while (true) {
			try {
				T result = future.get(POLL_MS, TimeUnit.MILLISECONDS);
				progress.run();
				return result;
			} catch (TimeoutException e) {
				progress.run();
			} catch (ExecutionException e) {
				throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
			}
		}
	}

	private void nikshayFailedList(SyncContext ctx, SyncRun.Item item) throws Exception {
		Map<String, Object> result = nikshaySyncStatusService.syncFailedPhaseStatuses(ctx.getSessionKey());
		int found = result.get("failedRecordsFound") instanceof Number
				? ((Number) result.get("failedRecordsFound")).intValue()
				: 0;
		ctx.report(item, found, found, 0);
	}

	private void inventory(SyncContext ctx, SyncRun.Item item) throws Exception {
		int done = inventoryDownload.downloadTransactionalData(ctx.getVanID(), ctx.getSessionKey(), "datasync");
		if (done <= 0)
			throw new IllegalStateException("Nothing was downloaded. Please contact the administrator.");
		ctx.report(item, 1, 1, 0);
	}

	private void masters(SyncContext ctx, SyncRun.Item item) throws Exception {
		Integer psm = dataSyncRepository.getVanProviderServiceMapID(ctx.getVanID());
		if (psm == null)
			throw new IllegalStateException("Van " + ctx.getVanID() + " was not found in the van master");
		String started = mastersDownload.downloadMasterDataFromServer(ctx.getSessionKey(), null, ctx.getVanID(),
				psm);
		if ("inProgress".equalsIgnoreCase(started))
			throw new IllegalStateException("A master download is already in progress");
		// the download works on its own thread; wait here until every table is done
		await(() -> {
			long deadline = System.currentTimeMillis() + MASTERS_MAX_WAIT_MS;
			int[] counts;
			do {
				Thread.sleep(500);
				counts = DownloadDataFromServerImpl.getDownloadCounts();
				if (System.currentTimeMillis() > deadline)
					throw new IllegalStateException("The master download did not finish in "
							+ (MASTERS_MAX_WAIT_MS / 60_000) + " minutes (" + counts[1] + " of " + counts[0]
							+ " tables done)");
			} while (counts[1] < counts[0]);
			return null;
		}, () -> {
			int[] counts = DownloadDataFromServerImpl.getDownloadCounts();
			ctx.report(item, counts[0], Math.max(0, counts[1] - counts[2]), Math.min(counts[2], counts[1]));
		});
		String failed = DownloadDataFromServerImpl.getFailedMasterNames();
		// the most important first, because a long text is cut off at its end
		item.setReasonIfFirst(Stream
				.of(DownloadDataFromServerImpl.getRejectionReasons(),
						failed.isBlank() ? "" : "Not downloaded: " + failed, DownloadDataFromServerImpl.getWarningsText())
				.filter(text -> !text.isBlank()).collect(Collectors.joining(". ")));
	}

	private void downSync(SyncContext ctx, SyncRun.Item item) throws Exception {
		Integer psm = dataSyncRepository.getVanProviderServiceMapID(ctx.getVanID());
		String summary = await(() -> downSync.startDownSync(ctx.getSessionKey(), null, ctx.getVanID(), psm), () -> {
			Map<String, Object> status = downSync.getDownSyncStatus();
			int total = number(status.get("totalTables"));
			int failed = number(status.get("failedTableCount"));
			ctx.report(item, total, Math.max(0, number(status.get("completedTables")) - failed), failed);
		});
		if ("inProgress".equalsIgnoreCase(summary))
			throw new IllegalStateException("A down-sync is already in progress");
		Object failedTables = downSync.getDownSyncStatus().get("failedTables");
		if (failedTables != null && !String.valueOf(failedTables).isBlank())
			item.setReasonIfFirst("Not downloaded: " + failedTables);
		logger.info("Down-sync run finished: {}", summary);
	}

	private static int number(Object value) {
		return value instanceof Number ? ((Number) value).intValue() : 0;
	}
}
