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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.Callable;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

class CentralHttpTest {

	private static final String URL = "http://central/sync";
	private static final String EXPIRED = "{\"statusCode\":5002,\"errorMessage\":\"Session is expired. Please login again.\"}";
	private static final String OK = "{\"statusCode\":200,\"errorMessage\":\"Success\",\"data\":{}}";

	private CentralHttp http;
	private RestTemplate rest;

	@BeforeEach
	void setUp() {
		rest = mock(RestTemplate.class);
		http = new CentralHttp();
		ReflectionTestUtils.setField(http, "restTemplate", rest);
	}

	private SyncContext ctx(Callable<String> renewal) {
		SyncContext ctx = new SyncContext(new SyncRun(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, "nurse", 1L),
				mock(SyncRunStore.class), 403, "nurse", renewal);
		ctx.setSessionKey("OLD-KEY");
		return ctx;
	}

	private void answers(String first, String... more) {
		@SuppressWarnings("unchecked")
		ResponseEntity<String>[] rest2 = new ResponseEntity[more.length];
		for (int i = 0; i < more.length; i++)
			rest2[i] = new ResponseEntity<>(more[i], HttpStatus.OK);
		when(rest.exchange(eq(URL), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenReturn(new ResponseEntity<>(first, HttpStatus.OK), rest2);
	}

	@Test
	void anAnswerFromCentralIsReturnedAsIs() throws Exception {
		answers(OK);
		assertEquals(OK, http.post(URL, "{}", ctx(null)));
	}

	@Test
	void anExpiredSessionIsRenewedOnceAndTheCallIsSentAgain() throws Exception {
		answers(EXPIRED, OK);
		SyncContext ctx = ctx(() -> "NEW-KEY");

		assertEquals(OK, http.post(URL, "{}", ctx));

		assertEquals("NEW-KEY", ctx.getSessionKey());
		verify(rest, times(2)).exchange(eq(URL), eq(HttpMethod.POST), any(), eq(String.class));
	}

	@Test
	void anExpiredSessionThatCannotBeRenewedAsksForALogin() {
		answers(EXPIRED);
		SyncInterruptedException e = assertThrows(SyncInterruptedException.class,
				() -> http.post(URL, "{}", ctx(null)));
		assertTrue(e.isLoginNeeded());
	}

	@Test
	void aSessionStillRefusedAfterRenewalAsksForALogin() {
		answers(EXPIRED, EXPIRED);
		SyncInterruptedException e = assertThrows(SyncInterruptedException.class,
				() -> http.post(URL, "{}", ctx(() -> "NEW-KEY")));
		assertTrue(e.isLoginNeeded());
	}

	@Test
	void noConnectionInterruptsTheRun() {
		when(rest.exchange(eq(URL), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenThrow(new ResourceAccessException("connect timed out"));
		SyncInterruptedException e = assertThrows(SyncInterruptedException.class,
				() -> http.post(URL, "{}", ctx(null)));
		assertEquals(CentralHttp.NO_CONNECTION, e.getMessage());
		assertFalse(e.isLoginNeeded());
	}

	@Test
	void aGatewayErrorInterruptsTheRun() {
		when(rest.exchange(eq(URL), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY));
		assertThrows(SyncInterruptedException.class, () -> http.post(URL, "{}", ctx(null)));
	}

	@Test
	void anHttp401IsTreatedAsAnExpiredSession() throws Exception {
		when(rest.exchange(eq(URL), eq(HttpMethod.POST), any(), eq(String.class)))
				.thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED))
				.thenReturn(new ResponseEntity<>(OK, HttpStatus.OK));
		assertEquals(OK, http.post(URL, "{}", ctx(() -> "NEW-KEY")));
	}

	@Test
	void anEmptyAnswerInterruptsTheRun() {
		answers("");
		assertThrows(SyncInterruptedException.class, () -> http.post(URL, "{}", ctx(null)));
	}

	@Test
	void onlyTheSessionMessageCountsAsAnExpiredSession() {
		assertTrue(CentralHttp.isSessionExpired(EXPIRED));
		assertFalse(CentralHttp.isSessionExpired("{\"statusCode\":5002,\"errorMessage\":\"User is not mapped\"}"));
		assertFalse(CentralHttp.isSessionExpired(OK));
		assertFalse(CentralHttp.isSessionExpired("<html>"));
	}

	@Test
	void aStopDoesNotWaitForARequestThatIsOnItsWay() throws Exception {
		java.util.concurrent.CountDownLatch sent = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
		when(rest.exchange(eq(URL), eq(HttpMethod.POST), any(), eq(String.class))).thenAnswer(inv -> {
			sent.countDown();
			// a request that central takes a long time to answer
			release.await(30, java.util.concurrent.TimeUnit.SECONDS);
			return new ResponseEntity<>(OK, HttpStatus.OK);
		});
		SyncContext ctx = ctx(null);
		java.util.concurrent.ExecutorService caller = java.util.concurrent.Executors.newSingleThreadExecutor();
		try {
			java.util.concurrent.Future<String> call = caller.submit(() -> http.post(URL, "{}", ctx));
			assertTrue(sent.await(5, java.util.concurrent.TimeUnit.SECONDS));
			long asked = System.currentTimeMillis();
			ctx.cancel();
			java.util.concurrent.ExecutionException e = assertThrows(java.util.concurrent.ExecutionException.class,
					() -> call.get(5, java.util.concurrent.TimeUnit.SECONDS));
			assertTrue(e.getCause() instanceof SyncCancelledException);
			assertTrue(System.currentTimeMillis() - asked < 3000);

			// the next run's request goes out only after the one left behind has ended
			java.util.concurrent.Future<String> next = caller.submit(() -> http.post(URL, "{}", ctx(null)));
			assertThrows(java.util.concurrent.TimeoutException.class,
					() -> next.get(CentralHttp.STOP_CHECK_MS * 3, java.util.concurrent.TimeUnit.MILLISECONDS));
			org.mockito.Mockito.verify(rest, org.mockito.Mockito.times(1)).exchange(eq(URL), eq(HttpMethod.POST),
					any(), eq(String.class));
			release.countDown();
			assertEquals(OK, next.get(5, java.util.concurrent.TimeUnit.SECONDS));
		} finally {
			release.countDown();
			caller.shutdownNow();
		}
	}

	@Test
	void aRunThatIsNotStoppedWaitsForASlowAnswer() throws Exception {
		when(rest.exchange(eq(URL), eq(HttpMethod.POST), any(), eq(String.class))).thenAnswer(inv -> {
			Thread.sleep(CentralHttp.STOP_CHECK_MS * 3);
			return new ResponseEntity<>(OK, HttpStatus.OK);
		});
		assertEquals(OK, http.post(URL, "{}", ctx(null)));
	}
}
