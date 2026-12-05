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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.data.syncActivity_syncLayer.DataSyncGroups;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncUtilityClass;
import com.iemr.mmu.repo.login.MasterVanRepo;
import com.iemr.mmu.repo.syncActivity_syncLayer.SyncUtilityClassRepo;
import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncActivity.UploadDataToServerImpl;

/**
 * Uploads the waiting rows of ONE table from a local database to a real central server, through the real upload
 * step, HTTP client and SQL. Skipped unless everything it needs is named:
 *
 * -Dsync.it.jdbcUrl=jdbc:mysql://127.0.0.1:3318/db_iemr -Dsync.it.user=root -Dsync.it.password=
 * -Dsync.it.uploadUrl=https://central/mmu-api/dataSync/van-to-server -Dsync.it.centralKey=session key of a
 * central login -Dsync.it.table=t_BenVisitDetail -Dsync.it.vanId=409 -Dsync.it.syncedBy=user
 *
 * It writes to the central server. To keep that small it refuses to run when more than 10 rows of the table are
 * waiting.
 */
class SyncUploadCentralIT {

	private static final int MOST_ROWS = 10;

	private JdbcTemplate jdbc;
	private DataSyncRepository repo;
	private RecordUploadStep step;
	private String table;
	private int vanId;
	private String centralKey;

	@BeforeEach
	void setUp() throws Exception {
		String url = System.getProperty("sync.it.jdbcUrl");
		String uploadUrl = System.getProperty("sync.it.uploadUrl");
		centralKey = System.getProperty("sync.it.centralKey");
		table = System.getProperty("sync.it.table");
		assumeTrue(url != null && uploadUrl != null && centralKey != null && table != null,
				"needs sync.it.jdbcUrl, sync.it.uploadUrl, sync.it.centralKey and sync.it.table");
		vanId = Integer.parseInt(System.getProperty("sync.it.vanId", "0"));

		DriverManagerDataSource dataSource = new DriverManagerDataSource(url,
				System.getProperty("sync.it.user", "root"), System.getProperty("sync.it.password", ""));
		jdbc = new JdbcTemplate(dataSource);
		repo = new DataSyncRepository();
		ReflectionTestUtils.setField(repo, "dataSource", dataSource);
		ReflectionTestUtils.setField(repo, "syncutilityClassRepo", mock(SyncUtilityClassRepo.class));

		Map<String, Object> row = jdbc.queryForMap("SELECT SchemaName, TableName, VanColumnName, ServerColumnName,"
				+ " VanAutoIncColumnName, SyncTableGroupID FROM db_iemr.m_synctabledetail"
				+ " WHERE LOWER(TableName) = LOWER(?) ORDER BY SyncTableDetailID DESC LIMIT 1", table);
		SyncUtilityClass t = new SyncUtilityClass();
		t.setSchemaName((String) row.get("SchemaName"));
		t.setTableName((String) row.get("TableName"));
		t.setVanColumnName((String) row.get("VanColumnName"));
		t.setServerColumnName((String) row.get("ServerColumnName"));
		t.setVanAutoIncColumnName((String) row.get("VanAutoIncColumnName"));
		table = t.getTableName();
		DataSyncGroups group = new DataSyncGroups();
		group.setSyncTableGroupID(((Number) row.get("SyncTableGroupID")).intValue());
		group.setSyncTableGroupName("Test group");

		UploadDataToServerImpl uploadTables = mock(UploadDataToServerImpl.class);
		when(uploadTables.getDataSyncGroups()).thenReturn(List.of(group));
		when(uploadTables.getVanAndServerColumns(any())).thenReturn(List.of(t));
		MasterVanRepo vans = mock(MasterVanRepo.class);
		List<Integer> facility = jdbc.queryForList("SELECT FacilityID FROM db_iemr.m_van WHERE VanID = ?",
				Integer.class, vanId);
		when(vans.getFacilityID(vanId)).thenReturn(facility.isEmpty() ? null : facility.get(0));

		CentralHttp http = new CentralHttp();
		ReflectionTestUtils.setField(http, "connectTimeoutMs", 15000);
		ReflectionTestUtils.setField(http, "readTimeoutMs", 120000);
		http.init();

		step = new RecordUploadStep();
		ReflectionTestUtils.setField(step, "uploadTables", uploadTables);
		ReflectionTestUtils.setField(step, "dataSyncRepository", repo);
		ReflectionTestUtils.setField(step, "masterVanRepo", vans);
		ReflectionTestUtils.setField(step, "centralHttp", http);
		ReflectionTestUtils.setField(step, "dataSyncUploadUrl", uploadUrl);
		ReflectionTestUtils.setField(step, "batchSize", 2);
		ReflectionTestUtils.setField(step, "pageSize", 2);
	}

	private SyncRun.Item run(String firstKey) throws Exception {
		SyncRunStore store = new SyncRunStore();
		ReflectionTestUtils.setField(store, "dataSource", jdbc.getDataSource());
		SyncRun run = new SyncRun(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL,
				System.getProperty("sync.it.syncedBy", "sync-it"), System.currentTimeMillis());
		store.insertRun(run);
		// the run starts with the given key; when central says it is expired, the real one takes its place
		SyncContext ctx = new SyncContext(run, store, vanId, run.getStartedBy(), () -> centralKey);
		ctx.setSessionKey(firstKey);
		step.plan(ctx);
		SyncRun.Item item = run.getItems().get(0);
		System.out.println("SYNC-E2E planned: " + item.getTotal() + " row(s) of " + table + " waiting");
		assertTrue(item.getTotal() <= MOST_ROWS,
				item.getTotal() + " rows are waiting; this check sends at most " + MOST_ROWS);
		step.run(ctx);
		run.setOutcome(SyncRun.Outcome.SUCCESS);
		run.setFinishedAt(System.currentTimeMillis());
		store.updateRun(run);
		System.out.println("SYNC-E2E run " + run.getId() + ": status " + item.getStatus() + ", accepted "
				+ item.getAccepted() + ", not accepted " + item.getRejected() + ", reason " + item.getFirstReason()
				+ ", key renewed " + !firstKey.equals(ctx.getSessionKey()));
		return item;
	}

	@Test
	void waitingRowsGoToCentralAndAreMarkedUploaded() throws Exception {
		int waiting = repo.countPendingUpload("db_iemr", table);
		assumeTrue(waiting > 0, "nothing is waiting in " + table);

		SyncRun.Item item = run(centralKey);

		assertEquals(waiting, item.getAccepted(), "central accepted every waiting row: " + item.getFirstReason());
		assertEquals(SyncRun.ItemStatus.DONE, item.getStatus());
		assertEquals(0, repo.countPendingUpload("db_iemr", table), "nothing is waiting after the upload");
	}

	@Test
	void anExpiredCentralSessionIsRenewedAndTheBatchIsSentAgain() throws Exception {
		int waiting = repo.countPendingUpload("db_iemr", table);
		assumeTrue(waiting > 0, "nothing is waiting in " + table);

		SyncRun.Item item = run("this-session-key-does-not-exist");

		assertEquals(waiting, item.getAccepted(), "central accepted every waiting row: " + item.getFirstReason());
		assertEquals(0, repo.countPendingUpload("db_iemr", table));
	}
}
