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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.data.syncActivity_syncLayer.DataSyncGroups;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncUtilityClass;
import com.iemr.mmu.repo.login.MasterVanRepo;
import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncActivity.UploadDataToServerImpl;

class RecordUploadStepTest {

	private static final String URL = "http://central/sync";

	private RecordUploadStep step;
	private UploadDataToServerImpl uploadTables;
	private DataSyncRepository repo;
	private CentralHttp http;
	private SyncContext ctx;

	@BeforeEach
	void setUp() throws Exception {
		uploadTables = mock(UploadDataToServerImpl.class);
		repo = mock(DataSyncRepository.class);
		http = mock(CentralHttp.class);
		MasterVanRepo vans = mock(MasterVanRepo.class);
		when(vans.getFacilityID(403)).thenReturn(7);

		step = new RecordUploadStep();
		ReflectionTestUtils.setField(step, "uploadTables", uploadTables);
		ReflectionTestUtils.setField(step, "dataSyncRepository", repo);
		ReflectionTestUtils.setField(step, "masterVanRepo", vans);
		ReflectionTestUtils.setField(step, "centralHttp", http);
		ReflectionTestUtils.setField(step, "dataSyncUploadUrl", URL);
		ReflectionTestUtils.setField(step, "batchSize", 2);
		ReflectionTestUtils.setField(step, "pageSize", 4);

		DataSyncGroups group = new DataSyncGroups();
		group.setSyncTableGroupID(1);
		group.setSyncTableGroupName("Visit");
		when(uploadTables.getDataSyncGroups()).thenReturn(List.of(group));

		SyncRun run = new SyncRun(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", 1L);
		ctx = new SyncContext(run, mock(SyncRunStore.class), 403, "nurse", null);
		ctx.setSessionKey("KEY");
	}

	private SyncUtilityClass table(String name) {
		SyncUtilityClass t = new SyncUtilityClass();
		t.setSchemaName("db_iemr");
		t.setTableName(name);
		t.setVanColumnName("VisitID,Name");
		t.setServerColumnName("VanSerialNo,Name");
		t.setVanAutoIncColumnName("VisitID");
		return t;
	}

	private void tables(String... names) throws Exception {
		List<SyncUtilityClass> list = new ArrayList<>();
		for (String n : names)
			list.add(table(n));
		when(uploadTables.getVanAndServerColumns(1)).thenReturn(list);
	}

	private List<Map<String, Object>> rows(int from, int to) {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (int i = from; i <= to; i++) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("VisitID", i);
			row.put("Name", "n" + i);
			row.put(DataSyncRepository.LAST_MOD_ALIAS, "2026-12-01 10:00:0" + i);
			rows.add(row);
		}
		return rows;
	}

	/** One table with the given rows waiting, all on the first page. */
	private void waiting(String name, List<Map<String, Object>> rows) throws Exception {
		when(repo.countPendingUpload("db_iemr", name)).thenReturn(rows.size());
		when(repo.autoLastModColumn("db_iemr", name)).thenReturn("LastModDate");
		when(repo.getUploadPage(eq("db_iemr"), eq(name), anyString(), eq("VisitID"), isNull(), anyInt(),
				eq("LastModDate"))).thenReturn(rows);
	}

	private static String records(String... keyAndResult) {
		StringBuilder sb = new StringBuilder();
		for (String r : keyAndResult) {
			String[] p = r.split(":", 2);
			sb.append(sb.length() == 0 ? "" : ",").append("{\"vanSerialNo\":\"").append(p[0]).append("\",\"success\":")
					.append(p[1].equals("ok"))
					.append(p[1].equals("ok") ? "" : ",\"reason\":\"" + p[1] + "\"").append("}");
		}
		return "{\"statusCode\":200,\"errorMessage\":\"Success\",\"data\":{\"records\":[" + sb + "]}}";
	}

	private SyncRun.Item item(String table) {
		return ctx.getRun().getItems().stream().filter(i -> table.equals(i.getTableName())).findFirst().orElseThrow();
	}

	private void planAndRun() throws Exception {
		step.plan(ctx);
		step.run(ctx);
	}

	@Test
	void acceptedRowsAreMarkedUploadedWithTheLastModifiedTimeTheyWereReadWith() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 2));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok", "2:ok"));

		planAndRun();

		@SuppressWarnings("unchecked")
		ArgumentCaptor<Map<String, String>> lastMod = ArgumentCaptor.forClass(Map.class);
		verify(repo).markUploaded(eq("db_iemr"), eq("t_visit"), eq("VisitID"), eq(List.of("1", "2")),
				lastMod.capture(), eq("LastModDate"), eq("nurse"));
		assertEquals("2026-12-01 10:00:01", lastMod.getValue().get("1"));
		assertEquals(SyncRun.ItemStatus.DONE, item("t_visit").getStatus());
		assertEquals(2, item("t_visit").getAccepted());
	}

	@Test
	void theLastModifiedMarkerIsNotSentToCentral() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 1));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok"));

		planAndRun();

		ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
		verify(http).post(eq(URL), body.capture(), eq(ctx));
		assertFalse(body.getValue().contains(DataSyncRepository.LAST_MOD_ALIAS));
		assertTrue(body.getValue().contains("\"serverColumns\":\"VanSerialNo,Name\""));
		assertTrue(body.getValue().contains("\"facilityID\":7"));
		assertTrue(body.getValue().contains("\"syncedBy\":\"nurse\""));
	}

	@Test
	void aRefusedRecordIsMarkedFailedWithItsReasonAndTheTableGoesOn() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 4));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:duplicate", "2:bad date"),
				records("3:ok", "4:ok"));

		planAndRun();

		verify(repo).updateProcessedFlagInVan("db_iemr", "t_visit", List.of("1"), "VisitID", "nurse", "F",
				"duplicate");
		verify(repo).updateProcessedFlagInVan("db_iemr", "t_visit", List.of("2"), "VisitID", "nurse", "F",
				"bad date");
		verify(repo).markUploaded(eq("db_iemr"), eq("t_visit"), eq("VisitID"), eq(List.of("3", "4")), any(),
				anyString(), anyString());
		SyncRun.Item item = item("t_visit");
		assertEquals(SyncRun.ItemStatus.PARTIAL, item.getStatus());
		assertEquals(2, item.getAccepted());
		assertEquals(2, item.getRejected());
		assertEquals("duplicate", item.getFirstReason());
	}

	@Test
	void anErrorForTheWholeBatchMarksItFailedAndLeavesTheRestOfTheTable() throws Exception {
		tables("t_visit", "t_vitals");
		waiting("t_visit", rows(1, 4));
		waiting("t_vitals", rows(1, 1));
		when(http.post(eq(URL), anyString(), eq(ctx)))
				.thenReturn("{\"statusCode\":5005,\"errorMessage\":\"bad SQL grammar\"}", records("1:ok"));

		planAndRun();

		verify(repo).updateProcessedFlagInVan("db_iemr", "t_visit", List.of("1", "2"), "VisitID", "nurse", "F",
				"bad SQL grammar");
		// the second batch of t_visit is not sent; the next table is
		verify(http, times(2)).post(eq(URL), anyString(), eq(ctx));
		assertEquals(SyncRun.ItemStatus.FAILED, item("t_visit").getStatus());
		assertEquals(SyncRun.ItemStatus.DONE, item("t_vitals").getStatus());
	}

	@Test
	void whenCentralCannotBeReachedNothingIsMarkedAndTheRunStops() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 2));
		when(http.post(eq(URL), anyString(), eq(ctx)))
				.thenThrow(new SyncInterruptedException(CentralHttp.NO_CONNECTION));

		step.plan(ctx);
		assertThrows(SyncInterruptedException.class, () -> step.run(ctx));

		verify(repo, never()).updateProcessedFlagInVan(anyString(), anyString(), anyList(), anyString(), anyString(),
				anyString(), anyString());
		verify(repo, never()).markUploaded(anyString(), anyString(), anyString(), anyList(), any(), any(),
				anyString());
	}

	@Test
	void anAnswerThatIsNotJsonInterruptsTheRunWithoutMarkingRows() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 2));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn("<html>Bad Gateway</html>");

		step.plan(ctx);
		assertThrows(SyncInterruptedException.class, () -> step.run(ctx));

		verify(repo, never()).updateProcessedFlagInVan(anyString(), anyString(), anyList(), anyString(), anyString(),
				anyString(), anyString());
	}

	@Test
	void aTableIsReadPageByPageInKeyOrder() throws Exception {
		tables("t_visit");
		when(repo.countPendingUpload("db_iemr", "t_visit")).thenReturn(6);
		when(repo.getUploadPage(eq("db_iemr"), eq("t_visit"), anyString(), eq("VisitID"), isNull(), eq(4),
				isNull())).thenReturn(rows(1, 4));
		when(repo.getUploadPage(eq("db_iemr"), eq("t_visit"), anyString(), eq("VisitID"), eq(4), eq(4),
				isNull())).thenReturn(rows(5, 6));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok", "2:ok"), records("3:ok", "4:ok"),
				records("5:ok", "6:ok"));

		planAndRun();

		verify(http, times(3)).post(eq(URL), anyString(), eq(ctx));
		assertEquals(6, item("t_visit").getAccepted());
		// no automatic last-modified column on this table: rows are marked by key alone
		verify(repo, times(3)).markUploaded(eq("db_iemr"), eq("t_visit"), eq("VisitID"), anyList(), any(), isNull(),
				eq("nurse"));
	}

	@Test
	void rowsWithoutTheirSyncKeyAreReportedAndNotSent() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 2));
		when(repo.countPendingUpload("db_iemr", "t_visit")).thenReturn(5);
		when(repo.countPendingWithoutKey("db_iemr", "t_visit", "VisitID")).thenReturn(3);
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok", "2:ok"));

		planAndRun();

		SyncRun.Item item = item("t_visit");
		assertEquals(SyncRun.ItemStatus.PARTIAL, item.getStatus());
		assertEquals(2, item.getAccepted());
		assertEquals(5, item.getTotal());
		assertEquals("3 row(s) have no VisitID and cannot be sent", item.getFirstReason());
	}

	@Test
	void anAnswerThatLeavesOutASentRecordDoesNotReportTheTableAsDone() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 2));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok"));

		planAndRun();

		verify(repo).markUploaded(eq("db_iemr"), eq("t_visit"), eq("VisitID"), eq(List.of("1")), any(), anyString(),
				anyString());
		SyncRun.Item item = item("t_visit");
		assertEquals(SyncRun.ItemStatus.PARTIAL, item.getStatus());
		assertEquals("The central server did not answer for 1 of 2 records", item.getFirstReason());
	}

	@Test
	void anAnswerAboutARowThatWasNotSentChangesNothing() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 2));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok", "2:ok", "18:ok", "19:bad"));

		planAndRun();

		verify(repo).markUploaded(eq("db_iemr"), eq("t_visit"), eq("VisitID"), eq(List.of("1", "2")), any(),
				anyString(), anyString());
		verify(repo, never()).updateProcessedFlagInVan(anyString(), anyString(), anyList(), anyString(), anyString(),
				anyString(), anyString());
		assertEquals(SyncRun.ItemStatus.DONE, item("t_visit").getStatus());
	}

	@Test
	void aTableWhoseColumnsCannotBeReadIsNotUploadedWithoutTheEditCheck() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 2));
		when(repo.autoLastModColumn("db_iemr", "t_visit")).thenThrow(new RuntimeException("lock wait timeout"));

		planAndRun();

		verify(http, never()).post(anyString(), anyString(), any());
		assertEquals(SyncRun.ItemStatus.FAILED, item("t_visit").getStatus());
	}

	@Test
	void aColumnListWithoutTheKeyStopsTheTableBeforeAnythingIsSent() throws Exception {
		tables("t_visit");
		List<Map<String, Object>> rows = rows(1, 2);
		rows.forEach(r -> r.remove("VisitID"));
		waiting("t_visit", rows);

		planAndRun();

		verify(http, never()).post(anyString(), anyString(), any());
		assertEquals(SyncRun.ItemStatus.FAILED, item("t_visit").getStatus());
		assertTrue(item("t_visit").getFirstReason().contains("does not include its key VisitID"));
	}

	@Test
	void theDocumentTableIsCountedAgainBecauseTheDocumentStepSetsItsRowsToWaiting() throws Exception {
		tables("tb_diagnostic_document");
		// nothing waiting when the run was planned, one row after the documents went up
		when(repo.countPendingUpload("db_iemr", "tb_diagnostic_document")).thenReturn(0, 1);
		when(repo.autoLastModColumn("db_iemr", "tb_diagnostic_document")).thenReturn(null);
		when(repo.getUploadPage(eq("db_iemr"), eq("tb_diagnostic_document"), anyString(), eq("VisitID"), isNull(),
				anyInt(), isNull())).thenReturn(rows(1, 1));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok"));

		planAndRun();

		assertEquals(SyncRun.ItemStatus.DONE, item("tb_diagnostic_document").getStatus());
		assertEquals(1, item("tb_diagnostic_document").getAccepted());
	}

	@Test
	void aDocumentTableThatCannotBeCountedAgainIsReportedAsFailed() throws Exception {
		tables("tb_diagnostic_document");
		when(repo.countPendingUpload("db_iemr", "tb_diagnostic_document")).thenReturn(0)
				.thenThrow(new IllegalStateException("connection lost"));

		planAndRun();

		verify(http, never()).post(anyString(), anyString(), any());
		assertEquals(SyncRun.ItemStatus.FAILED, item("tb_diagnostic_document").getStatus());
		assertTrue(item("tb_diagnostic_document").getFirstReason().contains("connection lost"));
	}

	@Test
	void aTableWithNothingWaitingIsSkippedAndNotRead() throws Exception {
		tables("t_visit");
		when(repo.countPendingUpload("db_iemr", "t_visit")).thenReturn(0);

		planAndRun();

		assertEquals(SyncRun.ItemStatus.SKIPPED, item("t_visit").getStatus());
		verify(repo, never()).getUploadPage(anyString(), anyString(), anyString(), anyString(), any(), anyInt(),
				any());
	}

	@Test
	void aTableThatCannotBeCountedIsReportedAndTheOthersStillUpload() throws Exception {
		tables("t_broken", "t_visit");
		when(repo.countPendingUpload("db_iemr", "t_broken")).thenThrow(new RuntimeException("bad SQL grammar"));
		waiting("t_visit", rows(1, 1));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(records("1:ok"));

		planAndRun();

		assertEquals(SyncRun.ItemStatus.FAILED, item("t_broken").getStatus());
		assertTrue(item("t_broken").getFirstReason().contains("bad SQL grammar"));
		assertEquals(SyncRun.ItemStatus.DONE, item("t_visit").getStatus());
	}

	@Test
	void theBeneficiaryIdMappingTableIsAcceptedOnItsSuccessMessage() throws Exception {
		tables("m_beneficiaryregidmapping");
		waiting("m_beneficiaryregidmapping", rows(1, 2));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(
				"{\"statusCode\":200,\"errorMessage\":\"Success\",\"data\":{\"response\":\"Sync successful for m_beneficiaryregidmapping.\"}}");

		planAndRun();

		verify(repo).markUploaded(eq("db_iemr"), eq("m_beneficiaryregidmapping"), eq("VisitID"),
				eq(List.of("1", "2")), any(), anyString(), anyString());
	}

	@Test
	void aStoppedRunDoesNotSendTheNextBatch() throws Exception {
		tables("t_visit");
		waiting("t_visit", rows(1, 4));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenAnswer(inv -> {
			ctx.cancel();
			return records("1:ok", "2:ok");
		});

		step.plan(ctx);
		assertThrows(SyncCancelledException.class, () -> step.run(ctx));

		verify(http, times(1)).post(eq(URL), anyString(), eq(ctx));
		// the batch that was sent is still marked
		verify(repo).markUploaded(eq("db_iemr"), eq("t_visit"), eq("VisitID"), eq(List.of("1", "2")), any(),
				anyString(), anyString());
	}
}
