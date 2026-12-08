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
package com.iemr.mmu.controller.stoptb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.iemr.mmu.service.stoptb.ClinicalAssessmentService;
import com.iemr.mmu.utils.response.OutputResponse;

import io.swagger.v3.oas.annotations.Operation;

/**
 * Stop TB "Clinical Assessment &amp; Diagnosis" line list. Beneficiaries are
 * listed automatically from their screening/diagnostic data — there is no
 * manual referral into this list.
 */
@RestController
@RequestMapping(value = "/stopTb/clinicalAssessment", headers = "Authorization", consumes = "application/json", produces = "application/json")
// The list carries beneficiary PII (name, phone, DOB), so it is limited to the clinical roles that
// work it - the same roles as /clinicalDocument, whose X-ray upload this list feeds. MMU has no
// user-to-village assignment to check villageID against (camp staff move between villages).
@PreAuthorize("hasRole('NURSE') || hasRole('DOCTOR') || hasRole('LAB_TECHNICIAN') || hasRole('LABTECHNICIAN') "
		+ "|| hasRole('RADIOLOGIST') || hasRole('RADIOGRAPHER')")
public class ClinicalAssessmentController {
	private static final Logger logger = LoggerFactory.getLogger(ClinicalAssessmentController.class);

	@Autowired
	private ClinicalAssessmentService clinicalAssessmentService;

	@Operation(summary = "Line list of a village's beneficiaries for Clinical Assessment & Diagnosis: every "
			+ "beneficiary with a diagnostic order. Each row's categories lists the clinical rules it meets "
			+ "(abnormal CXR; CXR not done and symptomatic/at-risk; child 3-14), empty when none. "
			+ "Body: {\"villageID\": Integer (optional, omit to list all villages), "
			+ "\"beneficiaryID\": Long, \"beneficiaryRegID\": Long, \"beneficiaryName\": String, "
			+ "\"pageNo\": Integer (default 1), \"pageSize\": Integer (default 50, max 500)}")
	@PostMapping(value = "/getBeneficiaries")
	public String getBeneficiaries(@RequestBody String request) {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(clinicalAssessmentService.getLineList(request));
		} catch (IllegalArgumentException e) {
			response.setError(OutputResponse.OBJECT_FAILURE, e.getMessage());
		} catch (Exception e) {
			logger.error("Error fetching Clinical Assessment & Diagnosis line list", e);
			response.setError(OutputResponse.GENERIC_FAILURE, "Error while fetching the clinical assessment list");
		}
		// toStringWithSerialization keeps explicit nulls (e.g. "cxrResult": null), so every row has the same keys
		return response.toStringWithSerialization();
	}
}
