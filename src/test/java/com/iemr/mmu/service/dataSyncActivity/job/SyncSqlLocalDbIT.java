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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.repo.syncActivity_syncLayer.SyncUtilityClassRepo;
import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncLayerCentral.DiagnosticDocumentRepository;

/**
 * Runs the sync job's SQL against a real AMRIT database. Skipped unless a database is named:
 *
 * mvn test -Dmaven.test.skip=false -DENV_VAR=local -Dtest=SyncSqlLocalDbIT
 *     -Dsync.it.jdbcUrl=jdbc:mysql://127.0.0.1:3318/db_iemr -Dsync.it.user=root -Dsync.it.password=
 *
 * It writes to that database (run history rows, and the sync flags of one row per table, which it puts back), so
 * point it only at a local copy.
 */
class SyncSqlLocalDbIT {

	private JdbcTemplate jdbc;
	private DataSyncRepository repo;

	@BeforeEach
	void setUp() {
		String url = System.getProperty("sync.it.jdbcUrl");
		assumeTrue(url != null && !url.isBlank(), "no database named with -Dsync.it.jdbcUrl");
		DriverManagerDataSource dataSource = new DriverManagerDataSource(url,
				System.getProperty("sync.it.user", "root"), System.getProperty("sync.it.password", ""));
		jdbc = new JdbcTemplate(dataSource);
		repo = new DataSyncRepository();
		ReflectionTestUtils.setField(repo, "dataSource", dataSource);
		ReflectionTestUtils.setField(repo, "syncutilityClassRepo", mock(SyncUtilityClassRepo.class));
	}

	private List<Map<String, Object>> uploadTables() {
		return jdbc.queryForList("SELECT SchemaName, TableName, VanColumnName, VanAutoIncColumnName"
				+ " FROM db_iemr.m_synctabledetail WHERE IFNULL(Deleted, b'0') = b'0' AND IFNULL(IsMaster, b'0') = b'0'"
				+ " AND TableName IS NOT NULL ORDER BY SyncTableDetailID");
	}

	@Test
	void everyUploadTableCanBeCountedAndReadInPages() {
		List<String> problems = new ArrayList<>();
		int withLastMod = 0;
		int tables = 0;
		for (Map<String, Object> t : uploadTables()) {
			String schema = String.valueOf(t.get("SchemaName"));
			String table = String.valueOf(t.get("TableName"));
			String key = String.valueOf(t.get("VanAutoIncColumnName"));
			tables++;
			try {
				int waiting = repo.countPendingUpload(schema, table);
				String lastMod = repo.autoLastModColumn(schema, table);
				if (lastMod != null)
					withLastMod++;
				List<Map<String, Object>> page = repo.getUploadPage(schema, table,
						String.valueOf(t.get("VanColumnName")), key, null, 5, lastMod,
						lastMod == null ? null : repo.databaseNow());
				if (waiting > 0 && page.isEmpty())
					problems.add(table + ": " + waiting + " waiting but the page is empty");
				for (Map<String, Object> row : page) {
					if (!row.containsKey(key))
						problems.add(table + ": page rows have no key column " + key);
					if (lastMod != null && !row.containsKey(DataSyncRepository.LAST_MOD_ALIAS))
						problems.add(table + ": page rows have no last-modified marker");
					break;
				}
				if (page.size() == 5) {
					Object after = page.get(4).get(key);
					List<Map<String, Object>> next = repo.getUploadPage(schema, table,
							String.valueOf(t.get("VanColumnName")), key, after, 5, lastMod,
							lastMod == null ? null : repo.databaseNow());
					if (!next.isEmpty() && String.valueOf(next.get(0).get(key)).equals(String.valueOf(after)))
						problems.add(table + ": the second page repeats the last row of the first");
				}
			} catch (Exception e) {
				problems.add(table + ": " + e.getMessage());
			}
		}
		System.out.println("SYNC-IT upload tables: " + tables + ", with an automatic last-modified column: "
				+ withLastMod);
		problems.forEach(p -> System.out.println("SYNC-IT problem: " + p));
		assertTrue(tables > 0);
		assertTrue(problems.isEmpty(), problems.size() + " table(s) with problems, first: "
				+ (problems.isEmpty() ? "" : problems.get(0)));
	}

	/** Finds a table with a last-modified column and at least one row, and a column that can be edited. */
	private String[] rowToPlayWith() {
		for (Map<String, Object> t : uploadTables()) {
			String schema = String.valueOf(t.get("SchemaName"));
			String table = String.valueOf(t.get("TableName"));
			String key = String.valueOf(t.get("VanAutoIncColumnName"));
			try {
				String lastMod = repo.autoLastModColumn(schema, table);
				if (lastMod == null || !repo.getTableColumns(schema, table).contains("modifiedby"))
					continue;
				List<Map<String, Object>> rows = jdbc.queryForList("SELECT " + key + " FROM " + schema + "." + table
						+ " WHERE vanID IS NOT NULL ORDER BY " + key + " DESC LIMIT 1");
				if (!rows.isEmpty())
					return new String[] { schema, table, key, String.valueOf(rows.get(0).get(key)), lastMod,
							String.valueOf(t.get("VanColumnName")) };
			} catch (Exception e) {
				// try the next table
			}
		}
		return null;
	}

	private Map<String, Object> flags(String[] r) {
		return jdbc.queryForMap("SELECT Processed, SyncedDate, SyncedBy, SyncFailureReason, ModifiedBy, " + r[4]
				+ " AS lm FROM " + r[0] + "." + r[1] + " WHERE " + r[2] + " = ?", r[3]);
	}

	private void restore(String[] r, Map<String, Object> before) {
		jdbc.update("UPDATE " + r[0] + "." + r[1] + " SET Processed = ?, SyncedDate = ?, SyncedBy = ?,"
				+ " SyncFailureReason = ?, ModifiedBy = ?, " + r[4] + " = ? WHERE " + r[2] + " = ?",
				before.get("Processed"), before.get("SyncedDate"), before.get("SyncedBy"),
				before.get("SyncFailureReason"), before.get("ModifiedBy"), before.get("lm"), r[3]);
	}

	private Map<String, Object> readFromPage(String[] r) throws Exception {
		// the row was last modified in an earlier second, so the page read does not leave it out
		Thread.sleep(1100);
		Object afterKey = Long.parseLong(r[3]) - 1;
		List<Map<String, Object>> page = repo.getUploadPage(r[0], r[1], r[5], r[2], afterKey, 1, r[4],
				repo.databaseNow());
		assertEquals(1, page.size(), "the row waiting for upload is on the page");
		assertEquals(r[3], String.valueOf(page.get(0).get(r[2])));
		return page.get(0);
	}

	@Test
	void aRowIsMarkedUploadedOnlyIfItWasNotEditedAfterItWasRead() throws Exception {
		String[] r = rowToPlayWith();
		assumeTrue(r != null, "no table with a last-modified column and a row");
		System.out.println("SYNC-IT edit check on " + r[0] + "." + r[1] + " " + r[2] + "=" + r[3]);
		Map<String, Object> before = flags(r);
		try {
			jdbc.update("UPDATE " + r[0] + "." + r[1] + " SET Processed = 'N' WHERE " + r[2] + " = ?", r[3]);

			// read, then edited by a user before central's answer came back: stays waiting
			Map<String, Object> row = readFromPage(r);
			Map<String, String> lastModByKey = new HashMap<>();
			lastModByKey.put(r[3], String.valueOf(row.get(DataSyncRepository.LAST_MOD_ALIAS)));
			Thread.sleep(1100);
			jdbc.update("UPDATE " + r[0] + "." + r[1] + " SET ModifiedBy = 'sync-it-edit' WHERE " + r[2] + " = ?",
					r[3]);
			assertEquals(0, repo.markUploaded(r[0], r[1], r[2], List.of(r[3]), lastModByKey, r[4], "sync-it"));
			assertEquals("N", String.valueOf(flags(r).get("Processed")).trim());

			// read and not touched: marked
			row = readFromPage(r);
			lastModByKey.put(r[3], String.valueOf(row.get(DataSyncRepository.LAST_MOD_ALIAS)));
			assertEquals(1, repo.markUploaded(r[0], r[1], r[2], List.of(r[3]), lastModByKey, r[4], "sync-it"));
			Map<String, Object> after = flags(r);
			assertEquals("P", String.valueOf(after.get("Processed")).trim());
			assertEquals("sync-it", after.get("SyncedBy"));
			assertNotNull(after.get("SyncedDate"));
		} finally {
			restore(r, before);
		}
	}

	@Test
	void aRefusedRowIsListedUnderNeedsAttentionWithItsReason() throws Exception {
		String[] r = rowToPlayWith();
		assumeTrue(r != null, "no table with a row");
		Map<String, Object> before = flags(r);
		try {
			repo.updateProcessedFlagInVan(r[0], r[1], List.of(r[3]), r[2], "sync-it", "F", "sync-it reason");
			Integer failed = jdbc.queryForObject("SELECT COUNT(*) FROM " + r[0] + "." + r[1]
					+ " WHERE Processed = 'F' AND SyncFailureReason = 'sync-it reason'", Integer.class);
			assertEquals(1, failed);
			assertTrue(repo.countPendingUpload(r[0], r[1]) >= 1, "a refused row is waiting again");
		} finally {
			restore(r, before);
		}
	}

	@Test
	void onAVanAnEditOfAnUploadedRowMakesItWaitAgain() throws Exception {
		Integer triggers = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TRIGGERS"
				+ " WHERE TRIGGER_NAME LIKE 'trg_sync_edit_%'", Integer.class);
		assumeTrue(triggers != null && triggers > 0, "the edit triggers are not installed (AMRIT-DB V157)");
		String[] r = rowToPlayWith();
		assumeTrue(r != null, "no table with a row");
		SyncRunStore store = new SyncRunStore();
		ReflectionTestUtils.setField(store, "dataSource", jdbc.getDataSource());
		Map<String, Object> before = flags(r);
		String switchBefore = jdbc.queryForObject(
				"SELECT SettingValue FROM db_iemr.t_sync_local_setting WHERE SettingName = 'van_edit_resync'",
				String.class);
		try {
			store.enableEditResync();
			// uploaded by the sync
			repo.updateProcessedFlagInVan(r[0], r[1], List.of(r[3]), r[2], "sync-it", "P", "null");
			assertEquals("P", String.valueOf(flags(r).get("Processed")).trim());
			// edited by a user, by code that does not touch the sync flag
			jdbc.update("UPDATE " + r[0] + "." + r[1] + " SET ModifiedBy = 'sync-it-edit' WHERE " + r[2] + " = ?",
					r[3]);
			assertEquals("U", String.valueOf(flags(r).get("Processed")).trim());
			assertTrue(repo.countPendingUpload(r[0], r[1]) >= 1);
			// uploaded again
			repo.markUploaded(r[0], r[1], r[2], List.of(r[3]), new HashMap<>(), null, "sync-it");
			assertEquals("P", String.valueOf(flags(r).get("Processed")).trim());
		} finally {
			jdbc.update("UPDATE db_iemr.t_sync_local_setting SET SettingValue = ? WHERE SettingName = 'van_edit_resync'",
					switchBefore);
			restore(r, before);
		}
	}

	@Test
	void runsAreKeptAndReadBack() {
		SyncRunStore store = new SyncRunStore();
		ReflectionTestUtils.setField(store, "dataSource", jdbc.getDataSource());
		SyncRun run = new SyncRun(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "sync-it",
				System.currentTimeMillis());
		store.insertRun(run);
		assertTrue(run.getId() > 0, "t_sync_run exists and gave the run an id (AMRIT-DB V156)");
		try {
			SyncContext ctx = new SyncContext(run, store, 1, "sync-it", null);
			SyncRun.Item documents = ctx.addItem(SyncRun.STEP_DOCUMENTS, null, "Documents", null, null, 2);
			SyncRun.Item visit = ctx.addItem(SyncRun.STEP_RECORDS, 1, "Visit", "db_iemr", "t_benvisitdetail", 3);
			ctx.started(documents);
			ctx.progress(documents, 2, 0, null);
			ctx.finished(documents);
			ctx.started(visit);
			ctx.progress(visit, 1, 1, "duplicate row");

			// a restart while the run is active
			store.closeStaleRuns();
			SyncRun cutOff = store.findRun(run.getId());
			assertEquals(SyncRun.Outcome.INTERRUPTED, cutOff.getOutcome());
			assertEquals(SyncRunStore.STOPPED_BY_RESTART, cutOff.getMessage());
			assertEquals(2, cutOff.getItems().size());
			assertEquals(SyncRun.ItemStatus.DONE, cutOff.getItems().get(0).getStatus());
			assertEquals(SyncRun.ItemStatus.PENDING, cutOff.getItems().get(1).getStatus());
			assertEquals(1, cutOff.getItems().get(1).getAccepted());
			assertEquals("duplicate row", cutOff.getItems().get(1).getFirstReason());
			assertEquals(5, cutOff.getTotal());

			assertFalse(store.recentRuns(3).isEmpty());
			assertEquals(run.getId(), store.recentRuns(1).get(0).getId());
			assertTrue(cutOff.toJson().toString().contains("\"name\":\"Visit\""));
		} finally {
			jdbc.update("DELETE FROM db_iemr.t_sync_run_item WHERE SyncRunID = ?", run.getId());
			jdbc.update("DELETE FROM db_iemr.t_sync_run WHERE SyncRunID = ?", run.getId());
		}
	}

	@Test
	void documentsCanBeCountedAndListed() {
		DiagnosticDocumentRepository documents = new DiagnosticDocumentRepository();
		ReflectionTestUtils.setField(documents, "dataSource", jdbc.getDataSource());
		int all = documents.countPendingDocuments(true);
		int automatic = documents.countPendingDocuments(false);
		assertTrue(automatic <= all);
		assertEquals(all, documents.findPendingDocuments(true).size());
		assertEquals(automatic, documents.findPendingDocuments(false).size());
		assertNotNull(documents.getDocumentFailures());
		System.out.println("SYNC-IT documents waiting: " + all + ", of which an automatic run would send "
				+ automatic);
	}
}
