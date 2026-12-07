/*
* AMRIT – Accessible Medical Records via Integrated Technology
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
package com.iemr.mmu.service.dataSyncActivity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/***
 * @purpose Consent evidence files in the existing van upload (Consent-API feature 011). The consent tables (cm_)
 *          upload like every other table, but proof files (voice clips, signed-form photos) are kept encrypted on
 *          disk by the van's own Consent-API, not in the database. After the table upload this asks the local
 *          Consent-API to push every file whose row has reached central (POST
 *          /consent/v1/sync/evidence/push), passing the central session key the sync already holds. Nothing here
 *          ever fails the data sync: a failure is logged (class name only) and the files are retried at the next
 *          sync. Disabled when consentEvidencePushUrl is empty, or when there is no local login token (the
 *          automatic upload), in which case the next manual sync pushes them.
 */
@Component
public class ConsentEvidencePushClient {

	static final String SERVER_AUTHORIZATION = "ServerAuthorization";

	static final String JWT_HEADER = "JwtToken";

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	private final String pushUrl;

	private final RestTemplate restTemplate;

	@Autowired
	public ConsentEvidencePushClient(@Value("${consentEvidencePushUrl:}") String pushUrl,
			@Value("${consentEvidencePush.timeoutMs:300000}") int timeoutMs) {
		this(pushUrl, restTemplate(timeoutMs));
	}

	ConsentEvidencePushClient(String pushUrl, RestTemplate restTemplate) {
		this.pushUrl = pushUrl == null ? "" : pushUrl.trim();
		this.restTemplate = restTemplate;
	}

	private static RestTemplate restTemplate(int timeoutMs) {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(timeoutMs);
		factory.setReadTimeout(timeoutMs);
		return new RestTemplate(factory);
	}

	/***
	 * @param serverAuthorization central session key used for the upload
	 * @param jwtToken            the local login token (cookie) of the user running the sync; null for the
	 *                            automatic upload
	 * @return Consent-API's response body (counts), or null when skipped or failed
	 */
	public String pushAfterUpload(String serverAuthorization, String jwtToken) {
		if (pushUrl.isEmpty()) {
			return null;
		}
		if (jwtToken == null || jwtToken.isBlank() || serverAuthorization == null) {
			logger.info("Consent evidence push skipped: no local login; files are pushed at the next manual sync");
			return null;
		}
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);
		headers.set(JWT_HEADER, jwtToken);
		headers.set(SERVER_AUTHORIZATION, serverAuthorization);
		try {
			ResponseEntity<String> response = restTemplate.exchange(pushUrl, HttpMethod.POST,
					new HttpEntity<>("{}", headers), String.class);
			logger.info("Consent evidence push finished: {}", response.getBody());
			return response.getBody();
		} catch (RuntimeException e) {
			logger.warn("Consent evidence push failed ({}); files are retried at the next sync",
					e.getClass().getSimpleName());
			return null;
		}
	}
}
