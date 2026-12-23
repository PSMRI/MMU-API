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

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import com.iemr.mmu.utils.RestTemplateUtil;
import com.iemr.mmu.utils.response.OutputResponse;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * The one way sync steps call the central server. It has timeouts, and it decides what a failed call means:
 *
 * - no connection, a timeout, a 5xx or gateway answer, an empty answer: the run is interrupted
 *   ({@link SyncInterruptedException}); the caller marks nothing as failed
 * - central says the session is expired: a new session key is fetched once and the call is sent again
 * - anything else is an answer from central and is returned for the caller to read
 *
 * A call does not hold up a stop: when the run is asked to stop while a request is on its way, the request is
 * left behind and the run ends. Whatever that request carried stays unmarked on this laptop and is sent again
 * by the next run, which central accepts as the same rows and files. The next request waits until the one
 * left behind has ended.
 */
@Service
public class CentralHttp {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	static final String NO_CONNECTION = "No connection to the central server";
	static final String LOGIN_AGAIN = "The central login has expired. Please log in to the central server again.";

	@Value("${sync.http.connectTimeoutMs:15000}")
	private int connectTimeoutMs;

	@Value("${sync.http.readTimeoutMs:300000}")
	private int readTimeoutMs;

	// how often a waiting call looks whether the run was asked to stop
	static final long STOP_CHECK_MS = 250;

	private RestTemplate restTemplate;

	// the request itself runs here, so that the sync thread can leave it when the run is stopped
	private final ExecutorService calls = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "sync-http");
		t.setDaemon(true);
		return t;
	});

	// a request left behind by a stop; central may still be working on it
	private volatile Future<String> leftBehind;

	@PreDestroy
	public void shutdown() {
		calls.shutdownNow();
	}

	@PostConstruct
	public void init() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(connectTimeoutMs);
		factory.setReadTimeout(readTimeoutMs);
		restTemplate = new RestTemplate(factory);
	}

	/**
	 * POSTs a JSON body to central with the run's session key.
	 *
	 * @return the answer body, never empty
	 */
	public String post(String url, String jsonBody, SyncContext ctx)
			throws SyncInterruptedException, SyncCancelledException {
		String body = stoppable(url, jsonBody, ctx);
		if (!isSessionExpired(body))
			return body;
		logger.info("Central session expired during the sync - getting a new one");
		boolean renewed;
		try {
			renewed = ctx.renewSessionKey();
		} catch (Exception e) {
			throw new SyncInterruptedException(NO_CONNECTION + ": " + e.getMessage());
		}
		if (!renewed)
			throw new SyncInterruptedException(LOGIN_AGAIN, true);
		body = stoppable(url, jsonBody, ctx);
		if (isSessionExpired(body))
			throw new SyncInterruptedException(LOGIN_AGAIN, true);
		return body;
	}

	/** Sends the request and waits for its answer, giving up the wait as soon as the run is asked to stop. */
	private String stoppable(String url, String jsonBody, SyncContext ctx)
			throws SyncInterruptedException, SyncCancelledException {
		// central must not get the same rows twice at the same moment: a request left behind by a stop is
		// allowed to end before the next one goes out
		Future<String> earlier = leftBehind;
		while (earlier != null && !earlier.isDone()) {
			ctx.checkCancelled();
			try {
				Thread.sleep(STOP_CHECK_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new SyncCancelledException();
			}
		}
		leftBehind = null;
		String sessionKey = ctx.getSessionKey();
		Future<String> call = calls.submit(() -> exchange(url, HttpMethod.POST, jsonBody, sessionKey));
		while (true) {
			try {
				return call.get(STOP_CHECK_MS, TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				if (ctx.isCancelled()) {
					// not cancelled: the request cannot be taken back, it is only no longer waited for
					leftBehind = call;
					logger.info("Sync stopped while a request to the central server was on its way");
					throw new SyncCancelledException();
				}
			} catch (InterruptedException e) {
				leftBehind = call;
				Thread.currentThread().interrupt();
				throw new SyncCancelledException();
			} catch (ExecutionException e) {
				if (e.getCause() instanceof SyncInterruptedException)
					throw (SyncInterruptedException) e.getCause();
				if (e.getCause() instanceof RuntimeException)
					throw (RuntimeException) e.getCause();
				throw new SyncInterruptedException(NO_CONNECTION + ": " + e.getCause().getMessage());
			}
		}
	}

	private String exchange(String url, HttpMethod method, String jsonBody, String sessionKey)
			throws SyncInterruptedException {
		HttpEntity<Object> request = RestTemplateUtil.createRequestEntity(jsonBody, sessionKey, "datasync");
		ResponseEntity<String> response;
		try {
			response = restTemplate.exchange(url, method, request, String.class);
		} catch (ResourceAccessException e) {
			throw new SyncInterruptedException(NO_CONNECTION);
		} catch (HttpStatusCodeException e) {
			int status = e.getStatusCode().value();
			if (status == 401)
				return sessionExpiredBody();
			// a 5xx, or a 4xx such as 404 or 413 from a proxy in between, is not central judging the records
			throw new SyncInterruptedException("The central server answered with an error (HTTP " + status + ")");
		}
		String body = response == null ? null : response.getBody();
		if (body == null || body.isBlank())
			throw new SyncInterruptedException("The central server sent an empty answer");
		return body;
	}

	/** True when any HTTP answer comes back from the address within a few seconds. */
	public boolean isReachable(String url, int timeoutMs) {
		try {
			SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
			factory.setConnectTimeout(timeoutMs);
			factory.setReadTimeout(timeoutMs);
			new RestTemplate(factory).exchange(url, HttpMethod.GET, HttpEntity.EMPTY, String.class);
			return true;
		} catch (HttpStatusCodeException e) {
			// central answered, even if only to refuse a request without a login
			return true;
		} catch (Exception e) {
			return false;
		}
	}

	private static String sessionExpiredBody() {
		return new JSONObject().put("statusCode", OutputResponse.USERID_FAILURE)
				.put("errorMessage", "Session is expired. Please login again.").toString();
	}

	/**
	 * Central answers a call with an invalid or expired session key with HTTP 200 and statusCode 5002
	 * "Session is expired. Please login again." The same code is used for other login errors, so the text is
	 * checked too.
	 */
	static boolean isSessionExpired(String body) {
		try {
			JSONObject obj = new JSONObject(body);
			return obj.optInt("statusCode") == OutputResponse.USERID_FAILURE
					&& obj.optString("errorMessage", "").toLowerCase().contains("session");
		} catch (Exception e) {
			return false;
		}
	}
}
