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

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

/**
 * Keeps sync runs in db_iemr.t_sync_run and t_sync_run_item, so the last runs can be shown after a restart.
 *
 * The history is a record of the sync, not part of it: when a write fails (for example on a database that does
 * not have the tables yet) it is logged and the sync carries on.
 */
@Service
public class SyncRunStore {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	static final String STOPPED_BY_RESTART = "Stopped: the service was restarted";

	@Autowired
	private DataSource dataSource;

	private JdbcTemplate jdbcTemplate;

	private JdbcTemplate jdbc() {
		if (jdbcTemplate == null)
			jdbcTemplate = new JdbcTemplate(dataSource);
		return jdbcTemplate;
	}

	private static Timestamp ts(long millis) {
		return millis <= 0 ? null : new Timestamp(millis);
	}

	private static long millis(Object value) {
		if (value instanceof Timestamp)
			return ((Timestamp) value).getTime();
		if (value instanceof java.time.LocalDateTime)
			return Timestamp.valueOf((java.time.LocalDateTime) value).getTime();
		return 0;
	}

	public void insertRun(SyncRun run) {
		try {
			KeyHolder keys = new GeneratedKeyHolder();
			jdbc().update(con -> {
				PreparedStatement ps = con.prepareStatement(
						"INSERT INTO db_iemr.t_sync_run (TriggerType, Scope, StartedBy, StartedAt, Outcome, CurrentStep)"
								+ " VALUES (?, ?, ?, ?, ?, ?)",
						Statement.RETURN_GENERATED_KEYS);
				ps.setString(1, run.getTrigger().name());
				ps.setString(2, run.getScope().name());
				ps.setString(3, run.getStartedBy());
				ps.setTimestamp(4, ts(run.getStartedAt()));
				ps.setString(5, run.getOutcome().name());
				ps.setString(6, run.getCurrentStep());
				return ps;
			}, keys);
			if (keys.getKey() != null)
				run.setId(keys.getKey().longValue());
		} catch (Exception e) {
			logger.warn("Sync run not recorded: {}", e.getMessage());
		}
	}

	public void updateRun(SyncRun run) {
		if (run.getId() <= 0)
			return;
		try {
			jdbc().update(
					"UPDATE db_iemr.t_sync_run SET FinishedAt = ?, Outcome = ?, CurrentStep = ?, Message = ?,"
							+ " Total = ?, Done = ?, Rejected = ? WHERE SyncRunID = ?",
					ts(run.getFinishedAt()), run.getOutcome().name(), run.getCurrentStep(), run.getMessage(),
					run.getTotal(), run.getDone(), run.getRejected(), run.getId());
		} catch (Exception e) {
			logger.warn("Sync run {} not updated: {}", run.getId(), e.getMessage());
		}
	}

	public void insertItem(SyncRun run, SyncRun.Item item) {
		if (run.getId() <= 0)
			return;
		try {
			KeyHolder keys = new GeneratedKeyHolder();
			jdbc().update(con -> {
				PreparedStatement ps = con.prepareStatement(
						"INSERT INTO db_iemr.t_sync_run_item (SyncRunID, SeqNo, Step, GroupName, SchemaName, TableName,"
								+ " Status, Total, FirstReason) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
						Statement.RETURN_GENERATED_KEYS);
				ps.setLong(1, run.getId());
				ps.setInt(2, item.getSeqNo());
				ps.setString(3, item.getStep());
				ps.setString(4, item.getGroupName());
				ps.setString(5, item.getSchemaName());
				ps.setString(6, item.getTableName());
				ps.setString(7, item.getStatus().name());
				ps.setInt(8, item.getTotal());
				ps.setString(9, item.getFirstReason());
				return ps;
			}, keys);
			if (keys.getKey() != null)
				item.setId(keys.getKey().longValue());
		} catch (Exception e) {
			logger.warn("Sync run item not recorded: {}", e.getMessage());
		}
	}

	public void updateItem(SyncRun.Item item) {
		if (item.getId() <= 0)
			return;
		try {
			jdbc().update(
					"UPDATE db_iemr.t_sync_run_item SET Status = ?, Total = ?, Done = ?, Accepted = ?, Rejected = ?,"
							+ " FirstReason = ?, StartedAt = ?, FinishedAt = ? WHERE SyncRunItemID = ?",
					item.getStatus().name(), item.getTotal(), item.getDone(), item.getAccepted(), item.getRejected(),
					item.getFirstReason(), ts(item.getStartedAt()), ts(item.getFinishedAt()), item.getId());
		} catch (Exception e) {
			logger.warn("Sync run item {} not updated: {}", item.getId(), e.getMessage());
		}
	}

	/**
	 * Tells the database that this server is a van: the edit triggers (AMRIT-DB dbiemr V167, dbidentity V44)
	 * then set an uploaded row back to waiting when it is edited. On the central server this is never called and
	 * the triggers do nothing.
	 */
	public void enableEditResync() {
		try {
			jdbc().update("INSERT INTO db_iemr.t_sync_local_setting (SettingName, SettingValue)"
					+ " VALUES ('van_edit_resync', '1') ON DUPLICATE KEY UPDATE SettingValue = '1'");
		} catch (Exception e) {
			logger.warn("Edited rows are not marked for upload by the database on this server: {}", e.getMessage());
		}
	}

	/** A run still marked as running when the service starts was cut off by the restart. */
	public void closeStaleRuns() {
		try {
			jdbc().update("UPDATE db_iemr.t_sync_run_item i JOIN db_iemr.t_sync_run r ON r.SyncRunID = i.SyncRunID"
					+ " SET i.Status = 'PENDING' WHERE r.Outcome = 'RUNNING' AND i.Status = 'RUNNING'");
			int closed = jdbc().update(
					"UPDATE db_iemr.t_sync_run SET Outcome = 'INTERRUPTED', FinishedAt = NOW(), Message = ?"
							+ " WHERE Outcome = 'RUNNING'",
					STOPPED_BY_RESTART);
			if (closed > 0)
				logger.info("{} sync run(s) left running by a restart closed as interrupted", closed);
		} catch (Exception e) {
			logger.warn("Sync run history not available: {}", e.getMessage());
		}
	}

	public void trim(int keepDays) {
		try {
			jdbc().update("DELETE i FROM db_iemr.t_sync_run_item i JOIN db_iemr.t_sync_run r"
					+ " ON r.SyncRunID = i.SyncRunID WHERE r.StartedAt < NOW() - INTERVAL ? DAY", keepDays);
			jdbc().update("DELETE FROM db_iemr.t_sync_run WHERE StartedAt < NOW() - INTERVAL ? DAY", keepDays);
		} catch (Exception e) {
			logger.warn("Sync run history not trimmed: {}", e.getMessage());
		}
	}

	/** The latest runs, newest first, each with its items. */
	public List<SyncRun> recentRuns(int limit) {
		try {
			return load(jdbc().queryForList(
					"SELECT * FROM db_iemr.t_sync_run ORDER BY SyncRunID DESC LIMIT ?", Math.max(1, limit)));
		} catch (Exception e) {
			logger.warn("Sync run history not read: {}", e.getMessage());
			return new ArrayList<>();
		}
	}

	public SyncRun findRun(long id) {
		try {
			List<SyncRun> runs = load(
					jdbc().queryForList("SELECT * FROM db_iemr.t_sync_run WHERE SyncRunID = ?", id));
			return runs.isEmpty() ? null : runs.get(0);
		} catch (Exception e) {
			logger.warn("Sync run {} not read: {}", id, e.getMessage());
			return null;
		}
	}

	private List<SyncRun> load(List<Map<String, Object>> runRows) {
		Map<Long, SyncRun> runs = new LinkedHashMap<>();
		for (Map<String, Object> r : runRows) {
			SyncRun run = new SyncRun(SyncRun.Scope.valueOf(String.valueOf(r.get("Scope"))),
					SyncRun.Trigger.valueOf(String.valueOf(r.get("TriggerType"))), (String) r.get("StartedBy"),
					millis(r.get("StartedAt")));
			run.setId(((Number) r.get("SyncRunID")).longValue());
			run.setFinishedAt(millis(r.get("FinishedAt")));
			run.setOutcome(SyncRun.Outcome.valueOf(String.valueOf(r.get("Outcome"))));
			run.setCurrentStep((String) r.get("CurrentStep"));
			run.setMessage((String) r.get("Message"));
			runs.put(run.getId(), run);
		}
		if (runs.isEmpty())
			return new ArrayList<>();
		StringBuilder items = new StringBuilder("SELECT * FROM db_iemr.t_sync_run_item WHERE SyncRunID IN (");
		for (int n = 0; n < runs.size(); n++)
			items.append(n == 0 ? "?" : ",?");
		items.append(") ORDER BY SyncRunID, SeqNo");
		for (Map<String, Object> i : jdbc().queryForList(items.toString(), runs.keySet().toArray())) {
			SyncRun run = runs.get(((Number) i.get("SyncRunID")).longValue());
			if (run == null)
				continue;
			SyncRun.Item item = new SyncRun.Item(((Number) i.get("SeqNo")).intValue(), (String) i.get("Step"), null,
					(String) i.get("GroupName"), (String) i.get("SchemaName"), (String) i.get("TableName"),
					((Number) i.get("Total")).intValue());
			item.setId(((Number) i.get("SyncRunItemID")).longValue());
			item.add(((Number) i.get("Accepted")).intValue(), ((Number) i.get("Rejected")).intValue(),
					(String) i.get("FirstReason"));
			item.setTotal(((Number) i.get("Total")).intValue());
			item.setStatus(SyncRun.ItemStatus.valueOf(String.valueOf(i.get("Status"))));
			item.setStartedAt(millis(i.get("StartedAt")));
			item.setFinishedAt(millis(i.get("FinishedAt")));
			run.getItems().add(item);
		}
		return new ArrayList<>(runs.values());
	}

	/** The key of a section in {@link #lastSentBySection()}: its step and group. */
	static String sectionKey(String step, String groupName) {
		return step + "|" + (groupName == null ? "" : groupName);
	}

	/**
	 * When each section last had something accepted by the central server, in milliseconds, from the kept
	 * history. A section with nothing accepted in that time has no entry.
	 */
	public Map<String, Long> lastSentBySection() {
		Map<String, Long> lastSent = new LinkedHashMap<>();
		try {
			for (Map<String, Object> r : jdbc().queryForList(
					"SELECT Step, GroupName, MAX(FinishedAt) AS LastSent FROM db_iemr.t_sync_run_item"
							+ " WHERE Accepted > 0 AND FinishedAt IS NOT NULL GROUP BY Step, GroupName")) {
				long at = millis(r.get("LastSent"));
				if (at > 0)
					lastSent.put(sectionKey((String) r.get("Step"), (String) r.get("GroupName")), at);
			}
		} catch (Exception e) {
			logger.warn("Last sent times not read: {}", e.getMessage());
		}
		return lastSent;
	}
}
