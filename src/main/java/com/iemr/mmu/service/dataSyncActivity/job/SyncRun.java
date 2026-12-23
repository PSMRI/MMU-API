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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One data sync run and its items. An item is one line of the run: the documents, one uploaded table, or one
 * download. The run that is active lives in memory and is read by the status call while the worker thread
 * updates it, so every field that changes is volatile.
 */
public class SyncRun {

	public enum Scope {
		UPLOAD, NIKSHAY_FAILED, INVENTORY, MASTERS, DOWNSYNC
	}

	public enum Trigger {
		MANUAL, ONLINE, SCHEDULE, LOGIN
	}

	public enum Outcome {
		RUNNING, SUCCESS, PARTIAL, FAILED, INTERRUPTED, CANCELLED
	}

	public enum ItemStatus {
		PENDING, RUNNING, DONE, PARTIAL, FAILED, SKIPPED
	}

	public static final String STEP_CONNECT = "CONNECT";
	public static final String STEP_DOCUMENTS = "DOCUMENTS";
	public static final String STEP_RECORDS = "RECORDS";
	public static final String STEP_BENID = "BENID";
	public static final String STEP_NIKSHAY_FAILED = "NIKSHAY_FAILED";
	public static final String STEP_INVENTORY = "INVENTORY";
	public static final String STEP_MASTERS = "MASTERS";
	public static final String STEP_DOWNSYNC = "DOWNSYNC";

	private volatile long id;
	private final Scope scope;
	private final Trigger trigger;
	private final String startedBy;
	private final long startedAt;
	private volatile long finishedAt;
	private volatile Outcome outcome = Outcome.RUNNING;
	private volatile String currentStep = STEP_CONNECT;
	private volatile String message;
	private final List<Item> items = new CopyOnWriteArrayList<>();

	public SyncRun(Scope scope, Trigger trigger, String startedBy, long startedAt) {
		this.scope = scope;
		this.trigger = trigger;
		this.startedBy = startedBy;
		this.startedAt = startedAt;
	}

	public static class Item {
		private volatile long id;
		private final int seqNo;
		private final String step;
		private final Integer groupId;
		private final String groupName;
		private final String schemaName;
		private final String tableName;
		private volatile ItemStatus status = ItemStatus.PENDING;
		private volatile int total;
		private final AtomicInteger accepted = new AtomicInteger();
		private final AtomicInteger rejected = new AtomicInteger();
		private volatile String firstReason;
		private volatile long startedAt;
		private volatile long finishedAt;

		public Item(int seqNo, String step, Integer groupId, String groupName, String schemaName, String tableName,
				int total) {
			this.seqNo = seqNo;
			this.step = step;
			this.groupId = groupId;
			this.groupName = groupName;
			this.schemaName = schemaName;
			this.tableName = tableName;
			this.total = total;
		}

		public long getId() {
			return id;
		}

		public void setId(long id) {
			this.id = id;
		}

		public int getSeqNo() {
			return seqNo;
		}

		public String getStep() {
			return step;
		}

		public Integer getGroupId() {
			return groupId;
		}

		public String getGroupName() {
			return groupName;
		}

		public String getSchemaName() {
			return schemaName;
		}

		public String getTableName() {
			return tableName;
		}

		public ItemStatus getStatus() {
			return status;
		}

		public void setStatus(ItemStatus status) {
			this.status = status;
		}

		public int getTotal() {
			return total;
		}

		public void setTotal(int total) {
			this.total = total;
		}

		public int getAccepted() {
			return accepted.get();
		}

		public int getRejected() {
			return rejected.get();
		}

		/** Rows handled so far, accepted or not. */
		public int getDone() {
			return accepted.get() + rejected.get();
		}

		public String getFirstReason() {
			return firstReason;
		}

		public long getStartedAt() {
			return startedAt;
		}

		public void setStartedAt(long startedAt) {
			this.startedAt = startedAt;
		}

		public long getFinishedAt() {
			return finishedAt;
		}

		public void setFinishedAt(long finishedAt) {
			this.finishedAt = finishedAt;
		}

		/** Only the worker thread of the run calls this. */
		public void add(int acceptedRows, int rejectedRows, String reason) {
			int done = accepted.addAndGet(acceptedRows) + rejected.addAndGet(rejectedRows);
			// more rows can be waiting than were counted when the run was planned
			if (done > total)
				total = done;
			setReasonIfFirst(reason);
		}

		/** For work that reports running totals instead of batches. Only the worker thread of the run calls this. */
		public void set(int totalRows, int acceptedRows, int rejectedRows) {
			total = totalRows;
			accepted.set(acceptedRows);
			rejected.set(rejectedRows);
		}

		public void setReasonIfFirst(String reason) {
			if (firstReason == null && reason != null && !reason.isBlank())
				firstReason = reason.length() > 500 ? reason.substring(0, 500) : reason;
		}

		JSONObject toJson() {
			JSONObject o = new JSONObject();
			o.put("schema", schemaName == null ? JSONObject.NULL : schemaName);
			o.put("table", tableName == null ? JSONObject.NULL : tableName);
			o.put("status", status.name());
			o.put("total", total);
			o.put("done", getDone());
			o.put("accepted", accepted.get());
			o.put("rejected", rejected.get());
			o.put("firstReason", firstReason == null ? JSONObject.NULL : firstReason);
			return o;
		}
	}

	public long getId() {
		return id;
	}

	public void setId(long id) {
		this.id = id;
	}

	public Scope getScope() {
		return scope;
	}

	public Trigger getTrigger() {
		return trigger;
	}

	public String getStartedBy() {
		return startedBy;
	}

	public long getStartedAt() {
		return startedAt;
	}

	public long getFinishedAt() {
		return finishedAt;
	}

	public void setFinishedAt(long finishedAt) {
		this.finishedAt = finishedAt;
	}

	public Outcome getOutcome() {
		return outcome;
	}

	public void setOutcome(Outcome outcome) {
		this.outcome = outcome;
	}

	public String getCurrentStep() {
		return currentStep;
	}

	public void setCurrentStep(String currentStep) {
		this.currentStep = currentStep;
	}

	public String getMessage() {
		return message;
	}

	public void setMessage(String message) {
		this.message = message == null || message.length() <= 500 ? message : message.substring(0, 500);
	}

	public List<Item> getItems() {
		return items;
	}

	public boolean isRunning() {
		return outcome == Outcome.RUNNING;
	}

	public int getTotal() {
		int n = 0;
		for (Item i : items)
			n += i.getTotal();
		return n;
	}

	public int getDone() {
		int n = 0;
		for (Item i : items)
			n += i.getDone();
		return n;
	}

	public int getRejected() {
		int n = 0;
		for (Item i : items)
			n += i.getRejected();
		return n;
	}

	/** Run header only, for the history list. */
	public JSONObject toSummaryJson() {
		JSONObject o = new JSONObject();
		o.put("id", id);
		o.put("scope", scope.name());
		o.put("trigger", trigger.name());
		o.put("startedBy", startedBy == null ? JSONObject.NULL : startedBy);
		o.put("startedAt", startedAt);
		o.put("finishedAt", finishedAt);
		o.put("outcome", outcome.name());
		o.put("currentStep", currentStep == null ? JSONObject.NULL : currentStep);
		o.put("message", message == null ? JSONObject.NULL : message);
		o.put("total", getTotal());
		o.put("done", getDone());
		o.put("rejected", getRejected());
		return o;
	}

	/**
	 * Run with its sections. Items of the same step and group form one section (the documents, or one group of
	 * uploaded tables); an item that names a table is listed under its section.
	 */
	public JSONObject toJson() {
		JSONObject o = toSummaryJson();
		Map<String, List<Item>> bySection = new LinkedHashMap<>();
		for (Item i : items)
			bySection.computeIfAbsent(i.getStep() + "|" + (i.getGroupName() == null ? "" : i.getGroupName()),
					k -> new ArrayList<>()).add(i);
		JSONArray sections = new JSONArray();
		for (List<Item> sectionItems : bySection.values()) {
			Item first = sectionItems.get(0);
			JSONObject s = new JSONObject();
			s.put("step", first.getStep());
			s.put("name", first.getGroupName() == null ? JSONObject.NULL : first.getGroupName());
			int total = 0, done = 0, accepted = 0, rejected = 0;
			JSONArray tables = new JSONArray();
			for (Item i : sectionItems) {
				total += i.getTotal();
				done += i.getDone();
				accepted += i.getAccepted();
				rejected += i.getRejected();
				if (i.getTableName() != null)
					tables.put(i.toJson());
			}
			s.put("status", sectionStatus(sectionItems).name());
			s.put("total", total);
			s.put("done", done);
			s.put("accepted", accepted);
			s.put("rejected", rejected);
			s.put("firstReason", firstReason(sectionItems));
			s.put("tables", tables);
			sections.put(s);
		}
		o.put("sections", sections);
		return o;
	}

	private static Object firstReason(List<Item> sectionItems) {
		for (Item i : sectionItems)
			if (i.getFirstReason() != null)
				return i.getFirstReason();
		return JSONObject.NULL;
	}

	static ItemStatus sectionStatus(List<Item> sectionItems) {
		boolean anyRunning = false, anyPending = false, anyProblem = false, anyDone = false, allSkipped = true;
		for (Item i : sectionItems) {
			ItemStatus st = i.getStatus();
			anyRunning |= st == ItemStatus.RUNNING;
			anyPending |= st == ItemStatus.PENDING;
			anyProblem |= st == ItemStatus.FAILED || st == ItemStatus.PARTIAL;
			anyDone |= st == ItemStatus.DONE || st == ItemStatus.PARTIAL;
			allSkipped &= st == ItemStatus.SKIPPED;
		}
		if (anyRunning)
			return ItemStatus.RUNNING;
		if (allSkipped)
			return ItemStatus.SKIPPED;
		if (anyPending)
			// part of the section is done and the rest has not started: it is still being worked on
			return anyDone || anyProblem ? ItemStatus.RUNNING : ItemStatus.PENDING;
		if (!anyProblem)
			return ItemStatus.DONE;
		return anyDone ? ItemStatus.PARTIAL : ItemStatus.FAILED;
	}
}
