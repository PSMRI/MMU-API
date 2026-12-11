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
package com.iemr.mmu.service.dataSyncActivity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class ConsentEvidencePushClientTest {

	private static final String URL = "http://localhost:8095/consentapi/consent/v1/sync/evidence/push";

	@Test
	void springCreatesTheClientWithAndWithoutSettings() {
		try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
			context.register(ConsentEvidencePushClient.class);
			context.refresh();
			ConsentEvidencePushClient client = context.getBean(ConsentEvidencePushClient.class);
			assertNull(client.pushAfterUpload("central-key", "jwt"));
		}
	}

	@Test
	void pushesWithTheLocalLoginAndTheCentralKey() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo(URL)).andExpect(method(HttpMethod.POST))
				.andExpect(header("JwtToken", "local-jwt")).andExpect(header("ServerAuthorization", "central-key"))
				.andRespond(withSuccess("{\"data\":{\"pushed\":1}}", MediaType.APPLICATION_JSON));

		String body = new ConsentEvidencePushClient(URL, restTemplate).pushAfterUpload("central-key", "local-jwt");

		assertEquals("{\"data\":{\"pushed\":1}}", body);
		server.verify();
	}

	@Test
	void aFailureNeverFailsTheSync() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo(URL)).andRespond(withServerError());

		assertNull(new ConsentEvidencePushClient(URL, restTemplate).pushAfterUpload("central-key", "local-jwt"));
	}

	@Test
	void skippedWhenNotConfiguredOrWithoutALogin() {
		RestTemplate unused = new RestTemplate();
		assertNull(new ConsentEvidencePushClient("", unused).pushAfterUpload("k", "jwt"));
		assertNull(new ConsentEvidencePushClient(null, unused).pushAfterUpload("k", "jwt"));
		assertNull(new ConsentEvidencePushClient(URL, unused).pushAfterUpload("k", null));
		assertNull(new ConsentEvidencePushClient(URL, unused).pushAfterUpload("k", " "));
		assertNull(new ConsentEvidencePushClient(URL, unused).pushAfterUpload(null, "jwt"));
		assertNotNull(new ConsentEvidencePushClient(URL, 1000));
	}
}
