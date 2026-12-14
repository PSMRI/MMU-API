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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.service.benid.BenIdAutoTopUpService;
import com.iemr.mmu.service.benid.CentralAuthService;

class ConnectivityMonitorTest {

	private static final long MINUTE = 60_000L;

	private ConnectivityMonitor monitor;
	private CentralAuthService centralAuth;
	private SyncJobService job;
	private PendingCounter pending;
	private CentralHttp http;
	private BenIdAutoTopUpService benId;

	@BeforeEach
	void setUp() throws Exception {
		centralAuth = mock(CentralAuthService.class);
		job = mock(SyncJobService.class);
		pending = mock(PendingCounter.class);
		http = mock(CentralHttp.class);
		benId = mock(BenIdAutoTopUpService.class);
		when(centralAuth.isEnabled()).thenReturn(true);
		when(centralAuth.hasToken()).thenReturn(true);
		when(pending.anythingPending()).thenReturn(true);

		monitor = new ConnectivityMonitor();
		ReflectionTestUtils.setField(monitor, "centralAuthService", centralAuth);
		ReflectionTestUtils.setField(monitor, "syncJobService", job);
		ReflectionTestUtils.setField(monitor, "pendingCounter", pending);
		ReflectionTestUtils.setField(monitor, "centralHttp", http);
		ReflectionTestUtils.setField(monitor, "benIdAutoTopUpService", benId);
		ReflectionTestUtils.setField(monitor, "autoEnabled", true);
		ReflectionTestUtils.setField(monitor, "probeUrl", "http://central/sync");
		ReflectionTestUtils.setField(monitor, "probeTimeoutMs", 5000);
		ReflectionTestUtils.setField(monitor, "checkIntervalMs", 15 * MINUTE);
		ReflectionTestUtils.setField(monitor, "startJitterMs", 0L);
		ReflectionTestUtils.setField(monitor, "retryDelaysMs", new long[] { 5 * MINUTE, 15 * MINUTE });
	}

	private void reachable(boolean value) {
		when(http.isReachable(anyString(), anyInt())).thenReturn(value);
	}

	private void verifyStarts(int times, SyncRun.Trigger trigger) throws Exception {
		verify(job, times(times)).start(SyncRun.Scope.UPLOAD, trigger, null, null, null);
	}

	private SyncRun finished(SyncRun.Trigger trigger, SyncRun.Outcome outcome) {
		SyncRun run = new SyncRun(SyncRun.Scope.UPLOAD, trigger, "nurse", 1L);
		run.setOutcome(outcome);
		return run;
	}

	@Test
	void comingOnlineStartsAnUploadAndTopsUpBenIds() throws Exception {
		reachable(true);

		monitor.probe(1 * MINUTE);

		verifyStarts(1, SyncRun.Trigger.ONLINE);
		verify(benId).triggerNow();
		assertEquals(true, monitor.status().get("online"));
	}

	@Test
	void theStartAfterComingOnlineWaitsForItsRandomDelay() throws Exception {
		ReflectionTestUtils.setField(monitor, "startJitterMs", 10 * MINUTE);
		reachable(true);

		monitor.probe(1 * MINUTE);
		long startAt = (long) ReflectionTestUtils.getField(monitor, "startAt");
		if (startAt > 1 * MINUTE)
			verify(job, never()).start(any(), any(), any(), any(), any());
		assertTrue(startAt >= 1 * MINUTE && startAt <= 11 * MINUTE);

		monitor.probe(12 * MINUTE);
		verifyStarts(1, SyncRun.Trigger.ONLINE);
	}

	@Test
	void stayingOnlineLooksForWorkOnceEveryCheckInterval() throws Exception {
		reachable(true);

		monitor.probe(1 * MINUTE);
		monitor.probe(2 * MINUTE);
		monitor.probe(10 * MINUTE);
		verifyStarts(1, SyncRun.Trigger.ONLINE);
		verify(job, never()).start(SyncRun.Scope.UPLOAD, SyncRun.Trigger.SCHEDULE, null, null, null);

		monitor.probe(17 * MINUTE);
		verifyStarts(1, SyncRun.Trigger.SCHEDULE);
	}

	@Test
	void nothingStartsWhileOffline() throws Exception {
		reachable(false);

		monitor.probe(1 * MINUTE);
		monitor.probe(30 * MINUTE);

		verify(job, never()).start(any(), any(), any(), any(), any());
		assertEquals(false, monitor.status().get("online"));
	}

	@Test
	void nothingStartsWhenNothingIsWaiting() throws Exception {
		reachable(true);
		when(pending.anythingPending()).thenReturn(false);

		monitor.probe(1 * MINUTE);

		verify(job, never()).start(any(), any(), any(), any(), any());
	}

	@Test
	void nothingStartsWithoutAStoredCentralConnectionOrWhileARunIsActive() throws Exception {
		reachable(true);
		when(centralAuth.hasToken()).thenReturn(false);
		monitor.probe(1 * MINUTE);

		when(centralAuth.hasToken()).thenReturn(true);
		when(job.isRunning()).thenReturn(true);
		monitor.probe(20 * MINUTE);

		verify(job, never()).start(any(), any(), any(), any(), any());
	}

	@Test
	void withAutomaticSyncOffCentralIsStillWatchedButNothingStarts() throws Exception {
		ReflectionTestUtils.setField(monitor, "autoEnabled", false);
		reachable(true);

		monitor.probe(1 * MINUTE);
		monitor.afterLogin();

		verify(job, never()).start(any(), any(), any(), any(), any());
		verify(benId, never()).triggerNow();
		assertEquals(true, monitor.status().get("online"));
		assertEquals(false, monitor.status().get("enabled"));
	}

	@Test
	void aRunThatDidNotGoThroughDelaysTheNextAutomaticStart() throws Exception {
		reachable(true);
		long now = System.currentTimeMillis();
		monitor.onRunFinished(finished(SyncRun.Trigger.ONLINE, SyncRun.Outcome.INTERRUPTED));

		// the first wait is about 5 minutes: a check 2 minutes later starts nothing, one 20 minutes later does
		monitor.tryStart(SyncRun.Trigger.SCHEDULE, now + 2 * MINUTE);
		verify(job, never()).start(any(), any(), any(), any(), any());
		assertTrue(monitor.status().getBoolean("waitingAfterFailure"));

		monitor.tryStart(SyncRun.Trigger.SCHEDULE, now + 20 * MINUTE);
		verifyStarts(1, SyncRun.Trigger.SCHEDULE);
	}

	@Test
	void aStartThatFailsBeforeARunExistsAlsoDelaysTheNextAutomaticStart() throws Exception {
		long now = System.currentTimeMillis();
		when(centralAuth.hasToken()).thenReturn(true);
		when(job.start(any(), any(), any(), any(), any())).thenThrow(new IllegalArgumentException("vanID is missing"));

		monitor.tryStart(SyncRun.Trigger.SCHEDULE, now);
		verifyStarts(1, SyncRun.Trigger.SCHEDULE);
		assertTrue(monitor.status().getBoolean("waitingAfterFailure"));

		// about 5 minutes of waiting: a check 2 minutes later does not try again
		monitor.tryStart(SyncRun.Trigger.SCHEDULE, now + 2 * MINUTE);
		verifyStarts(1, SyncRun.Trigger.SCHEDULE);
	}

	@Test
	void aRunThatGoesThroughOrARunAUserStartsClearsTheWait() throws Exception {
		long now = System.currentTimeMillis();
		monitor.onRunFinished(finished(SyncRun.Trigger.ONLINE, SyncRun.Outcome.INTERRUPTED));
		monitor.onRunFinished(finished(SyncRun.Trigger.SCHEDULE, SyncRun.Outcome.PARTIAL));
		monitor.tryStart(SyncRun.Trigger.SCHEDULE, now + 1000);
		verifyStarts(1, SyncRun.Trigger.SCHEDULE);

		monitor.onRunFinished(finished(SyncRun.Trigger.ONLINE, SyncRun.Outcome.FAILED));
		monitor.onRunFinished(finished(SyncRun.Trigger.MANUAL, SyncRun.Outcome.INTERRUPTED));
		monitor.tryStart(SyncRun.Trigger.SCHEDULE, now + 2000);
		verifyStarts(2, SyncRun.Trigger.SCHEDULE);
		assertFalse(monitor.status().getBoolean("waitingAfterFailure"));
	}

	@Test
	void theMonitorDoesNothingWhereTheLaptopKeepsNoCentralConnection() {
		when(centralAuth.isEnabled()).thenReturn(false);

		monitor.scheduledProbe();

		verify(http, never()).isReachable(anyString(), anyInt());
		assertFalse(monitor.isAutoEnabled());
	}
}
