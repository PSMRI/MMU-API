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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncActivity.DownSyncDataFromServerImpl;
import com.iemr.mmu.service.dataSyncActivity.DownloadDataFromServerImpl;
import com.iemr.mmu.service.dataSyncActivity.DownloadDataFromServerTransactionalImpl;
import com.iemr.mmu.service.nikshay.NikshaySyncStatusService;

class CentralDownloadStepsTest {

	private CentralDownloadSteps steps;
	private NikshaySyncStatusService nikshay;
	private DownloadDataFromServerTransactionalImpl inventory;
	private DownSyncDataFromServerImpl downSync;
	private DataSyncRepository repo;
	private SyncContext ctx;

	@BeforeEach
	void setUp() {
		nikshay = mock(NikshaySyncStatusService.class);
		inventory = mock(DownloadDataFromServerTransactionalImpl.class);
		downSync = mock(DownSyncDataFromServerImpl.class);
		repo = mock(DataSyncRepository.class);
		when(repo.getVanProviderServiceMapID(403)).thenReturn(1726);

		steps = new CentralDownloadSteps();
		ReflectionTestUtils.setField(steps, "nikshaySyncStatusService", nikshay);
		ReflectionTestUtils.setField(steps, "inventoryDownload", inventory);
		ReflectionTestUtils.setField(steps, "mastersDownload", mock(DownloadDataFromServerImpl.class));
		ReflectionTestUtils.setField(steps, "downSync", downSync);
		ReflectionTestUtils.setField(steps, "dataSyncRepository", repo);

		ctx = new SyncContext(new SyncRun(SyncRun.Scope.INVENTORY, SyncRun.Trigger.MANUAL, "nurse", 1L),
				mock(SyncRunStore.class), 403, "nurse", null);
		ctx.setSessionKey("KEY");
	}

	private SyncRun.Item run(SyncRun.Scope scope) throws Exception {
		SyncStep step = steps.forScope(scope);
		step.plan(ctx);
		step.run(ctx);
		return ctx.getRun().getItems().get(0);
	}

	@Test
	void theNikshayFailedListIsFetchedWithTheRunsSessionKey() throws Exception {
		when(nikshay.syncFailedPhaseStatuses("KEY")).thenReturn(Map.of("failedRecordsFound", 7, "inserted", 7));

		SyncRun.Item item = run(SyncRun.Scope.NIKSHAY_FAILED);

		assertEquals(SyncRun.STEP_NIKSHAY_FAILED, item.getStep());
		assertEquals(SyncRun.ItemStatus.DONE, item.getStatus());
		assertEquals(7, item.getTotal());
		assertEquals(7, item.getAccepted());
	}

	@Test
	void anErrorFromCentralFailsTheItemWithItsMessage() throws Exception {
		when(nikshay.syncFailedPhaseStatuses("KEY"))
				.thenThrow(new Exception("failedBeneficiaries API returned 500: boom"));

		SyncRun.Item item = run(SyncRun.Scope.NIKSHAY_FAILED);

		assertEquals(SyncRun.ItemStatus.FAILED, item.getStatus());
		assertTrue(item.getFirstReason().contains("returned 500"));
	}

	@Test
	void noConnectionInterruptsTheRunInsteadOfFailingTheDownload() throws Exception {
		when(inventory.downloadTransactionalData(403, "KEY", "datasync"))
				.thenThrow(new RuntimeException("wrapped", new ResourceAccessException("connect timed out")));
		SyncStep step = steps.forScope(SyncRun.Scope.INVENTORY);
		step.plan(ctx);

		SyncInterruptedException e = assertThrows(SyncInterruptedException.class, () -> step.run(ctx));

		assertEquals(CentralHttp.NO_CONNECTION, e.getMessage());
	}

	@Test
	void theInventoryDownloadRunsForTheVanOfTheRun() throws Exception {
		when(inventory.downloadTransactionalData(403, "KEY", "datasync")).thenReturn(1);

		assertEquals(SyncRun.ItemStatus.DONE, run(SyncRun.Scope.INVENTORY).getStatus());
		verify(inventory).downloadTransactionalData(403, "KEY", "datasync");
	}

	@Test
	void anInventoryDownloadThatBringsNothingIsReportedAsFailed() throws Exception {
		when(inventory.downloadTransactionalData(403, "KEY", "datasync")).thenReturn(0);

		assertEquals(SyncRun.ItemStatus.FAILED, run(SyncRun.Scope.INVENTORY).getStatus());
	}

	@Test
	void theDownSyncReportsItsTableCountsAndTheTablesThatFailed() throws Exception {
		Map<String, Object> status = new LinkedHashMap<>();
		status.put("totalTables", 10);
		status.put("completedTables", 10);
		status.put("failedTableCount", 2);
		status.put("failedTables", "t_a | t_b | ");
		when(downSync.getDownSyncStatus()).thenReturn(status);
		when(downSync.startDownSync("KEY", null, 403, 1726)).thenReturn("8 of 10 tables");

		SyncRun.Item item = run(SyncRun.Scope.DOWNSYNC);

		assertEquals(SyncRun.ItemStatus.PARTIAL, item.getStatus());
		assertEquals(10, item.getTotal());
		assertEquals(8, item.getAccepted());
		assertEquals(2, item.getRejected());
		assertEquals("Not downloaded: t_a | t_b | ", item.getFirstReason());
	}

	@Test
	void aDownSyncAlreadyRunningElsewhereIsReported() throws Exception {
		when(downSync.getDownSyncStatus()).thenReturn(new LinkedHashMap<>());
		when(downSync.startDownSync("KEY", null, 403, 1726)).thenReturn("inProgress");

		SyncRun.Item item = run(SyncRun.Scope.DOWNSYNC);

		assertEquals(SyncRun.ItemStatus.FAILED, item.getStatus());
		assertTrue(item.getFirstReason().contains("already in progress"));
	}

	@Test
	void onlyNetworkErrorsCountAsNoConnection() {
		assertTrue(CentralDownloadSteps.isNoConnection(new java.net.UnknownHostException("central")));
		assertFalse(CentralDownloadSteps.isNoConnection(new IllegalStateException("bad data")));
		assertThrows(IllegalArgumentException.class, () -> steps.forScope(SyncRun.Scope.UPLOAD));
	}
}
