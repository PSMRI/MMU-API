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

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

/**
 * Connect and read timeouts for the download code that still makes its own central calls. Without them a
 * central server that stops answering part-way holds the download, and with it the sync job, for ever.
 */
public final class CentralTimeouts {

	static final int CONNECT_MS = 15_000;
	static final int READ_MS = 300_000;

	private CentralTimeouts() {
	}

	public static RestTemplate apply(RestTemplate restTemplate) {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(CONNECT_MS);
		factory.setReadTimeout(READ_MS);
		restTemplate.setRequestFactory(factory);
		return restTemplate;
	}
}
