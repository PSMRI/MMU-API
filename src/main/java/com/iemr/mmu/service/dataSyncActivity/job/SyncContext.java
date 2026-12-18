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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What a step needs while a run is going: the van, the user, the central session key, and the calls to report
 * progress. Progress goes to the run in memory (read by the status call) and to the run history.
 */
public class SyncContext {

	private final SyncRun run;
	private final SyncRunStore store;
	private final int vanID;
	private final String user;
	private final Callable<String> sessionKeyRenewal;
	private final AtomicBoolean cancelled = new AtomicBoolean(false);
	private volatile String sessionKey;
	private int nextSeqNo;
	private final Map<String, Object> plans = new HashMap<>();

	/**
	 * @param sessionKeyRenewal gets a new central session key from the stored central connection; null when the
	 *                          run uses the key of a Data Sync login, which cannot be renewed
	 */
	public SyncContext(SyncRun run, SyncRunStore store, int vanID, String user, Callable<String> sessionKeyRenewal) {
		this.run = run;
		this.store = store;
		this.vanID = vanID;
		this.user = user;
		this.sessionKeyRenewal = sessionKeyRenewal;
	}

	public SyncRun getRun() {
		return run;
	}

	public int getVanID() {
		return vanID;
	}

	public String getUser() {
		return user;
	}

	public String getSessionKey() {
		return sessionKey;
	}

	public void setSessionKey(String sessionKey) {
		this.sessionKey = sessionKey;
	}

	/**
	 * Replaces the central session key with a new one.
	 *
	 * @return false when this run cannot renew its key, or central no longer accepts the stored connection
	 */
	public boolean renewSessionKey() throws Exception {
		if (sessionKeyRenewal == null)
			return false;
		String renewed = sessionKeyRenewal.call();
		if (renewed == null)
			return false;
		sessionKey = renewed;
		return true;
	}

	/** What a step worked out in plan(), kept for its run(). */
	public void setPlan(String step, Object plan) {
		plans.put(step, plan);
	}

	public Object getPlan(String step) {
		return plans.get(step);
	}

	public void cancel() {
		cancelled.set(true);
	}

	public boolean isCancelled() {
		return cancelled.get();
	}

	/** Steps call this between batches. */
	public void checkCancelled() throws SyncCancelledException {
		if (cancelled.get() || Thread.currentThread().isInterrupted())
			throw new SyncCancelledException();
	}

	public void step(String step) {
		run.setCurrentStep(step);
		store.updateRun(run);
	}

	public synchronized SyncRun.Item addItem(String step, Integer groupId, String groupName, String schemaName,
			String tableName, int total) {
		SyncRun.Item item = new SyncRun.Item(nextSeqNo++, step, groupId, groupName, schemaName, tableName, total);
		if (total == 0)
			item.setStatus(SyncRun.ItemStatus.SKIPPED);
		run.getItems().add(item);
		store.insertItem(run, item);
		return item;
	}

	public void started(SyncRun.Item item) {
		item.setStatus(SyncRun.ItemStatus.RUNNING);
		item.setStartedAt(System.currentTimeMillis());
		store.updateItem(item);
	}

	public void progress(SyncRun.Item item, int accepted, int rejected, String reason) {
		item.add(accepted, rejected, reason);
		store.updateItem(item);
	}

	/** Progress of work that reports running totals. */
	public void report(SyncRun.Item item, int total, int accepted, int rejected) {
		item.set(total, accepted, rejected);
		store.updateItem(item);
	}

	/** Closes an item with the status its counts give. */
	public void finished(SyncRun.Item item) {
		SyncRun.ItemStatus status;
		if (item.getRejected() == 0)
			status = item.getDone() == 0 && item.getTotal() == 0 ? SyncRun.ItemStatus.SKIPPED
					: SyncRun.ItemStatus.DONE;
		else
			status = item.getAccepted() > 0 ? SyncRun.ItemStatus.PARTIAL : SyncRun.ItemStatus.FAILED;
		finished(item, status, null);
	}

	public void finished(SyncRun.Item item, SyncRun.ItemStatus status, String reason) {
		item.setReasonIfFirst(reason);
		item.setStatus(status);
		item.setFinishedAt(System.currentTimeMillis());
		store.updateItem(item);
	}
}
