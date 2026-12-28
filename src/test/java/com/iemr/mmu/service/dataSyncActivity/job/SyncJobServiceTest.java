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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.data.syncActivity_syncLayer.TempVan;
import com.iemr.mmu.repo.syncActivity_syncLayer.TempVanRepo;
import com.iemr.mmu.service.benid.BenIdAutoTopUpService;
import com.iemr.mmu.service.benid.CentralAuthService;

class SyncJobServiceTest {

	private SyncJobService service;
	private CentralAuthService centralAuth;
	private RecordUploadStep records;
	private DocumentUploadStep documents;
	private SyncRunStore store;
	private PendingCounter pending;
	private TempVanRepo vans;
	private BenIdAutoTopUpService benId;

	@BeforeEach
	void setUp() throws Exception {
		centralAuth = mock(CentralAuthService.class);
		records = mock(RecordUploadStep.class);
		documents = mock(DocumentUploadStep.class);
		when(documents.name()).thenReturn(SyncRun.STEP_DOCUMENTS);
		store = mock(SyncRunStore.class);
		pending = mock(PendingCounter.class);
		when(records.name()).thenReturn(SyncRun.STEP_RECORDS);
		when(centralAuth.getState()).thenReturn(CentralAuthService.State.DISABLED);
		when(pending.summary()).thenReturn(new JSONObject().put("records", 0).put("needsAttention", 0));

		service = new SyncJobService();
		ReflectionTestUtils.setField(service, "store", store);
		ReflectionTestUtils.setField(service, "centralAuthService", centralAuth);
		ReflectionTestUtils.setField(service, "pendingCounter", pending);
		ReflectionTestUtils.setField(service, "recordUploadStep", records);
		vans = mock(TempVanRepo.class);
		ReflectionTestUtils.setField(service, "tempVanRepo", vans);
		ReflectionTestUtils.setField(service, "documentUploadStep", documents);
		benId = mock(BenIdAutoTopUpService.class);
		ReflectionTestUtils.setField(service, "benIdAutoTopUpService", benId);
	}

	@AfterEach
	void tearDown() {
		service.shutdown();
	}

	private void storedConnection(String sessionKey) throws Exception {
		when(centralAuth.isEnabled()).thenReturn(true);
		when(centralAuth.hasToken()).thenReturn(true);
		when(centralAuth.getVanID()).thenReturn(403);
		when(centralAuth.getConnectedUser()).thenReturn("stoptb1");
		when(centralAuth.getCentralSessionKey()).thenReturn(sessionKey);
	}

	private SyncRun runWithKey() throws Exception {
		return service.startAndWait(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", 12, "SERVER-KEY");
	}

	@Test
	void aRunCannotStartWithoutACentralConnection() {
		assertThrows(SyncNotConnectedException.class,
				() -> service.start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", 12, null));
		assertFalse(service.isRunning());
	}

	@Test
	void everyStepIsPlannedBeforeAnyStepRuns() throws Exception {
		SyncRun run = runWithKey();

		InOrder order = inOrder(documents, records);
		order.verify(documents).plan(any());
		order.verify(records).plan(any());
		// documents go up before records
		order.verify(documents).run(any());
		order.verify(records).run(any());
		assertEquals(SyncRun.Outcome.SUCCESS, run.getOutcome());
		assertTrue(run.getFinishedAt() > 0);
		verify(pending).invalidate();
		assertSame(run, service.getLastRun());
		// central was reachable: the BenID pool is topped up if it is low
		verify(benId).triggerNow();
	}

	@Test
	void theDataSyncLoginKeyAndTheGivenVanAreUsedWhenNoConnectionIsStored() throws Exception {
		doAnswer(inv -> {
			SyncContext ctx = inv.getArgument(0);
			assertEquals("SERVER-KEY", ctx.getSessionKey());
			assertEquals(12, ctx.getVanID());
			assertEquals("nurse", ctx.getUser());
			assertFalse(ctx.renewSessionKey());
			return null;
		}).when(records).run(any());

		assertEquals(SyncRun.Outcome.SUCCESS, runWithKey().getOutcome());
	}

	@Test
	void theStoredCentralConnectionProvidesTheKeyTheVanAndTheUser() throws Exception {
		storedConnection("SESSION-KEY");
		doAnswer(inv -> {
			SyncContext ctx = inv.getArgument(0);
			assertEquals("SESSION-KEY", ctx.getSessionKey());
			assertEquals(403, ctx.getVanID());
			assertEquals("stoptb1", ctx.getUser());
			return null;
		}).when(records).run(any());

		SyncRun run = service.startAndWait(SyncRun.Scope.UPLOAD, SyncRun.Trigger.ONLINE, null, null, null);

		assertEquals(SyncRun.Outcome.SUCCESS, run.getOutcome());
		assertEquals("stoptb1", run.getStartedBy());
	}

	@Test
	void anExpiredStoredConnectionEndsTheRunAskingForALogin() throws Exception {
		storedConnection(null);

		SyncRun run = service.startAndWait(SyncRun.Scope.UPLOAD, SyncRun.Trigger.SCHEDULE, null, null, null);

		assertEquals(SyncRun.Outcome.INTERRUPTED, run.getOutcome());
		assertEquals(CentralHttp.LOGIN_AGAIN, run.getMessage());
		verify(records, never()).run(any());
	}

	@Test
	void aLostConnectionEndsTheRunAsInterruptedAndPutsTheCutOffItemBackToWaiting() throws Exception {
		doAnswer(inv -> {
			SyncContext ctx = inv.getArgument(0);
			ctx.started(ctx.addItem(SyncRun.STEP_RECORDS, 1, "Visit", "db_iemr", "t_visit", 5));
			throw new SyncInterruptedException(CentralHttp.NO_CONNECTION);
		}).when(records).run(any());

		SyncRun run = runWithKey();

		assertEquals(SyncRun.Outcome.INTERRUPTED, run.getOutcome());
		assertEquals(CentralHttp.NO_CONNECTION, run.getMessage());
		assertEquals(SyncRun.ItemStatus.PENDING, run.getItems().get(0).getStatus());
	}

	@Test
	void aRunWithATableThatWasNotFullyAcceptedIsPartial() throws Exception {
		doAnswer(inv -> {
			SyncContext ctx = inv.getArgument(0);
			SyncRun.Item item = ctx.addItem(SyncRun.STEP_RECORDS, 1, "Visit", "db_iemr", "t_visit", 2);
			ctx.progress(item, 1, 1, "duplicate");
			ctx.finished(item);
			return null;
		}).when(records).run(any());

		assertEquals(SyncRun.Outcome.PARTIAL, runWithKey().getOutcome());
	}

	@Test
	void anUnexpectedErrorEndsTheRunAsFailed() throws Exception {
		doThrow(new IllegalStateException("boom")).when(records).plan(any());

		SyncRun run = runWithKey();

		assertEquals(SyncRun.Outcome.FAILED, run.getOutcome());
		assertEquals("boom", run.getMessage());
	}

	@Test
	void onlyOneRunIsActiveAndASecondStartReturnsIt() throws Exception {
		CountDownLatch inStep = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		doAnswer(inv -> {
			inStep.countDown();
			release.await(5, TimeUnit.SECONDS);
			return null;
		}).when(records).run(any());

		SyncRun first = service.start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", 12, "SERVER-KEY");
		assertTrue(inStep.await(5, TimeUnit.SECONDS));
		SyncRun second = service.start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.ONLINE, "other", 12, "SERVER-KEY");

		assertSame(first, second);
		assertTrue(service.isRunning());
		assertThrows(SyncAlreadyRunningException.class, this::runWithKey);
		assertEquals("RUNNING", service.status().getJSONObject("run").getString("outcome"));
		release.countDown();
	}

	@Test
	void aRunStartedWhileThePreviousOneIsClosingKeepsItsStatusAndCanBeStopped() throws Exception {
		CountDownLatch secondInStep = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		java.util.concurrent.atomic.AtomicInteger stepRuns = new java.util.concurrent.atomic.AtomicInteger();
		java.util.concurrent.atomic.AtomicReference<SyncRun> second = new java.util.concurrent.atomic.AtomicReference<>();
		doAnswer(inv -> {
			if (stepRuns.incrementAndGet() == 2) {
				secondInStep.countDown();
				release.await(5, TimeUnit.SECONDS);
			}
			return null;
		}).when(records).run(any());
		// called while the first run is closing: its outcome is set, its handles are not yet cleared
		doAnswer(inv -> {
			if (second.get() == null)
				second.set(service.start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.ONLINE, "nurse", 12, "SERVER-KEY"));
			return null;
		}).when(pending).invalidate();

		SyncRun first = service.start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", 12, "SERVER-KEY");
		assertTrue(secondInStep.await(5, TimeUnit.SECONDS));

		assertFalse(first.isRunning());
		assertTrue(second.get() != first);
		assertTrue(service.isRunning());
		assertTrue(service.cancel());
		release.countDown();
	}

	@Test
	void aRunCanBeStoppedBetweenBatches() throws Exception {
		CountDownLatch inStep = new CountDownLatch(1);
		doAnswer(inv -> {
			SyncContext ctx = inv.getArgument(0);
			inStep.countDown();
			for (int i = 0; i < 500; i++) {
				ctx.checkCancelled();
				Thread.sleep(10);
			}
			return null;
		}).when(records).run(any());

		SyncRun run = service.start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", 12, "SERVER-KEY");
		assertTrue(inStep.await(5, TimeUnit.SECONDS));
		assertTrue(service.cancel());
		for (int i = 0; i < 500 && run.isRunning(); i++)
			Thread.sleep(10);

		assertEquals(SyncRun.Outcome.CANCELLED, run.getOutcome());
		assertFalse(service.cancel());
	}

	@Test
	void aDownloadScopeRunsItsOwnStepAndNotTheUpload() throws Exception {
		CentralDownloadSteps downloads = mock(CentralDownloadSteps.class);
		SyncStep masters = mock(SyncStep.class);
		when(masters.name()).thenReturn(SyncRun.STEP_MASTERS);
		when(downloads.forScope(SyncRun.Scope.MASTERS)).thenReturn(masters);
		ReflectionTestUtils.setField(service, "centralDownloadSteps", downloads);

		SyncRun run = service.startAndWait(SyncRun.Scope.MASTERS, SyncRun.Trigger.MANUAL, "nurse", 12, "SERVER-KEY");

		assertEquals(SyncRun.Outcome.SUCCESS, run.getOutcome());
		verify(masters).run(any());
		verify(records, never()).run(any());
		verify(documents, never()).run(any());
		// the BenID top-up belongs to the upload
		verify(benId, never()).triggerNow();
	}

	@Test
	void aCallerThatNamesNoVanGetsTheOneVanOfThisServer() throws Exception {
		TempVan van = new TempVan();
		van.setVanID(77);
		when(vans.getVanID()).thenReturn(new java.util.ArrayList<>(java.util.List.of(van)));
		doAnswer(inv -> {
			assertEquals(77, ((SyncContext) inv.getArgument(0)).getVanID());
			return null;
		}).when(records).run(any());

		SyncRun run = service.startAndWait(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, null, null, "SERVER-KEY");

		assertEquals(SyncRun.Outcome.SUCCESS, run.getOutcome());
	}

	@Test
	void withoutAVanARunDoesNotStart() {
		assertThrows(IllegalArgumentException.class,
				() -> service.start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", null, "SERVER-KEY"));
	}

	@Test
	void aDownloadFromCentralIsNotStoppedPartWay() throws Exception {
		CentralDownloadSteps downloads = mock(CentralDownloadSteps.class);
		SyncStep masters = mock(SyncStep.class);
		when(masters.name()).thenReturn(SyncRun.STEP_MASTERS);
		when(downloads.forScope(SyncRun.Scope.MASTERS)).thenReturn(masters);
		ReflectionTestUtils.setField(service, "centralDownloadSteps", downloads);
		CountDownLatch inStep = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		doAnswer(inv -> {
			inStep.countDown();
			release.await(5, TimeUnit.SECONDS);
			return null;
		}).when(masters).run(any());

		SyncRun run = service.start(SyncRun.Scope.MASTERS, SyncRun.Trigger.MANUAL, "nurse", 12, "SERVER-KEY");
		assertTrue(inStep.await(5, TimeUnit.SECONDS));

		assertFalse(service.cancel());
		release.countDown();
		for (int i = 0; i < 500 && run.isRunning(); i++)
			Thread.sleep(10);
		assertEquals(SyncRun.Outcome.SUCCESS, run.getOutcome());
	}

	@Test
	void listenersAreToldWhenARunIsClosed() throws Exception {
		java.util.List<SyncRun> closed = new java.util.ArrayList<>();
		service.addRunListener(closed::add);

		SyncRun run = runWithKey();

		assertEquals(java.util.List.of(run), closed);
		assertFalse(service.isRunning());
	}

	@Test
	void anInterruptedRunDoesNotTopUpBenIds() throws Exception {
		doThrow(new SyncInterruptedException(CentralHttp.NO_CONNECTION)).when(records).run(any());

		runWithKey();

		verify(benId, never()).triggerNow();
	}

	@Test
	void runsLeftRunningByARestartAreClosedAtStartUp() {
		service.init();
		verify(store).closeStaleRuns();
		// not a van: the edit triggers stay off
		verify(store, never()).enableEditResync();
	}

	@Test
	void aVanSwitchesOnTheEditTriggersAtStartUp() throws Exception {
		storedConnection("KEY");
		service.init();
		verify(store).enableEditResync();
	}

	@Test
	void everySectionOfTheStatusSaysWhenItLastSentSomething() throws Exception {
		doAnswer(inv -> {
			SyncContext ctx = inv.getArgument(0);
			ctx.finished(ctx.addItem(SyncRun.STEP_RECORDS, 1, "Visit", "db_iemr", "t_visit", 0));
			ctx.finished(ctx.addItem(SyncRun.STEP_RECORDS, 2, "Consent", "db_identity", "cm_consent", 0));
			return null;
		}).when(records).run(any());
		when(store.lastSentBySection()).thenReturn(java.util.Map.of("RECORDS|Visit", 1700000000000L));
		runWithKey();

		org.json.JSONArray sections = service.status().getJSONObject("lastRun").getJSONArray("sections");
		JSONObject visit = null, consent = null;
		for (int n = 0; n < sections.length(); n++) {
			JSONObject section = sections.getJSONObject(n);
			if ("Visit".equals(section.optString("name")))
				visit = section;
			if ("Consent".equals(section.optString("name")))
				consent = section;
		}
		assertEquals(1700000000000L, visit.getLong("lastSentAt"));
		assertTrue(consent.has("lastSentAt") && consent.isNull("lastSentAt"));
	}

	@Test
	void theLastSentTimesAreReadAgainAfterARun() throws Exception {
		service.status();
		service.status();
		verify(store, org.mockito.Mockito.times(0)).lastSentBySection();

		runWithKey();
		service.status();
		service.status();
		runWithKey();
		service.status();
		verify(store, org.mockito.Mockito.times(2)).lastSentBySection();
	}

	@Test
	void aServerThatIsNotAVanCountsNothingAsWaiting() throws Exception {
		// no central connection kept, and not exactly one van of its own: a central server
		when(vans.getVanID()).thenReturn(new java.util.ArrayList<>());

		JSONObject status = service.status();
		JSONObject summary = service.summary();

		assertFalse(status.getBoolean("van"));
		assertEquals(0, status.getJSONObject("pending").getLong("records"));
		assertFalse(summary.getBoolean("van"));
		assertEquals(0, summary.getLong("pendingRecords"));
		verify(pending, never()).summary();
	}

	@Test
	void aServerWithOneVanOfItsOwnIsAVan() throws Exception {
		TempVan own = new TempVan();
		own.setVanID(77);
		when(vans.getVanID()).thenReturn(new java.util.ArrayList<>(java.util.List.of(own)));
		when(pending.summary()).thenReturn(new JSONObject().put("records", 7).put("documents", 0).put("needsAttention", 0));

		assertTrue(service.status().getBoolean("van"));
		assertEquals(7, service.summary().getLong("pendingRecords"));
	}

	@Test
	void aServerThatKeepsACentralConnectionIsAVan() throws Exception {
		when(centralAuth.isEnabled()).thenReturn(true);
		when(vans.getVanID()).thenReturn(new java.util.ArrayList<>());

		assertTrue(service.summary().getBoolean("van"));
	}
}
