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
package com.iemr.mmu.service.stoptb;

import java.util.List;

import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.google.gson.GsonBuilder;
import com.iemr.mmu.repo.stoptb.ClinicalAssessmentRepository;
import com.iemr.mmu.repo.stoptb.ClinicalAssessmentRepository.ClinicalAssessmentBeneficiary;
import com.iemr.mmu.repo.stoptb.ClinicalAssessmentRepository.SearchCriteria;

/**
 * Stop TB "Clinical Assessment &amp; Diagnosis" line list — see
 * {@link ClinicalAssessmentRepository} for the listing rules and data sources.
 */
@Service
public class ClinicalAssessmentService {

	static final int DEFAULT_PAGE_SIZE = 50;
	static final int MAX_PAGE_SIZE = 500;
	static final int MAX_NAME_LENGTH = 100;

	@Autowired
	private ClinicalAssessmentRepository clinicalAssessmentRepository;

	public record ClinicalAssessmentPage(long totalCount, int pageNo, int pageSize,
			List<ClinicalAssessmentBeneficiary> beneficiaries) {
	}

	/**
	 * Request body: {"villageID": 123, "beneficiaryID": 1234567890,
	 * "beneficiaryRegID": 456, "beneficiaryName": "ram", "pageNo": 1, "pageSize": 50}
	 * — all optional; without villageID every beneficiary is listed.
	 *
	 * @throws IllegalArgumentException when the request is invalid (caller maps it to a 400-style error)
	 */
	public String getLineList(String requestJson) {
		SearchCriteria criteria = parseCriteria(requestJson);
		long total = clinicalAssessmentRepository.count(criteria);
		List<ClinicalAssessmentBeneficiary> rows = total == 0 ? List.of()
				: clinicalAssessmentRepository.find(criteria);
		ClinicalAssessmentPage page = new ClinicalAssessmentPage(total, criteria.pageNo(), criteria.pageSize(), rows);
		return new GsonBuilder().serializeNulls().create().toJson(page);
	}

	SearchCriteria parseCriteria(String requestJson) {
		if (requestJson == null || requestJson.isBlank()) {
			throw new IllegalArgumentException("Request body is required");
		}
		JSONObject obj;
		try {
			obj = new JSONObject(requestJson);
		} catch (Exception e) {
			throw new IllegalArgumentException("Request body must be a JSON object");
		}

		// Optional: without it every beneficiary is listed; with it, only that village's.
		Long villageID = optionalLong(obj, "villageID");
		if (villageID != null && (villageID <= 0 || villageID > Integer.MAX_VALUE)) {
			throw new IllegalArgumentException("villageID must be a positive number");
		}
		Long beneficiaryID = optionalLong(obj, "beneficiaryID");
		Long beneficiaryRegID = optionalLong(obj, "beneficiaryRegID");

		String name = obj.has("beneficiaryName") && !obj.isNull("beneficiaryName")
				? obj.get("beneficiaryName").toString().trim()
				: null;
		if (name != null && name.isEmpty()) {
			name = null;
		}
		if (name != null && name.length() > MAX_NAME_LENGTH) {
			throw new IllegalArgumentException("beneficiaryName must be at most " + MAX_NAME_LENGTH + " characters");
		}

		Long pageNo = optionalLong(obj, "pageNo");
		Long pageSize = optionalLong(obj, "pageSize");
		// checked on the long, before the int cast: (int) -4294967295L would otherwise become 1
		if ((pageNo != null && pageNo < 1) || (pageSize != null && pageSize < 1)) {
			throw new IllegalArgumentException("pageNo and pageSize must be positive numbers");
		}
		int page = pageNo == null ? 1 : (int) Math.min(pageNo, Integer.MAX_VALUE / MAX_PAGE_SIZE);
		int size = pageSize == null ? DEFAULT_PAGE_SIZE : (int) Math.min(pageSize, MAX_PAGE_SIZE);

		return new SearchCriteria(villageID == null ? null : villageID.intValue(), beneficiaryID, beneficiaryRegID,
				name, page, size);
	}

	/** Accepts the value as a JSON number or a numeric string; absent/null/blank means "not given". */
	private static Long optionalLong(JSONObject obj, String key) {
		if (!obj.has(key) || obj.isNull(key)) {
			return null;
		}
		String raw = obj.get(key).toString().trim();
		if (raw.isEmpty()) {
			return null;
		}
		try {
			return Long.valueOf(raw);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(key + " must be a number");
		}
	}
}
