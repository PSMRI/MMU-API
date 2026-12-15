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
package com.iemr.mmu.controller.dataSyncActivity;

import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncLayerCentral.DiagnosticDocumentRepository;
import com.iemr.mmu.service.dataSyncActivity.job.ConnectivityMonitor;
import com.iemr.mmu.service.dataSyncActivity.job.SyncJobService;
import com.iemr.mmu.service.dataSyncActivity.job.SyncNotConnectedException;
import com.iemr.mmu.service.dataSyncActivity.job.SyncRun;
import com.iemr.mmu.utils.response.OutputResponse;

import io.swagger.v3.oas.annotations.Operation;

/**
 * Data sync as a background job: start a run, read its progress, read past runs. The run keeps going whatever
 * the browser does; the Data Sync screen only reads the status.
 */
@RestController
@RequestMapping(value = "/dataSyncActivity/sync", headers = "Authorization", produces = "application/json")
@PreAuthorize("hasRole('DATASYNC') || hasRole('DATA_SYNC') ")
public class SyncJobController {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	@Autowired
	private SyncJobService syncJobService;

	@Autowired
	private ConnectivityMonitor connectivityMonitor;

	@Autowired
	private DataSyncRepository dataSyncRepository;

	@Autowired
	private DiagnosticDocumentRepository diagnosticDocumentRepository;

	@Operation(summary = "Start a data sync run in the background; returns the run that is active")
	@PostMapping(value = "/start")
	public String start(@RequestBody(required = false) String requestOBJ,
			@RequestHeader(value = "ServerAuthorization", required = false) String serverAuthorization) {
		OutputResponse response = new OutputResponse();
		try {
			JSONObject obj = requestOBJ == null || requestOBJ.isBlank() ? new JSONObject()
					: new JSONObject(requestOBJ);
			SyncRun.Scope scope = SyncRun.Scope.valueOf(obj.optString("scope", SyncRun.Scope.UPLOAD.name()));
			Integer vanID = obj.has("vanID") && !obj.isNull("vanID") ? obj.getInt("vanID") : null;
			boolean alreadyRunning = syncJobService.isRunning();
			SyncRun run = syncJobService.start(scope, SyncRun.Trigger.MANUAL, obj.optString("user", null), vanID,
					serverAuthorization);
			response.setResponse(new JSONObject().put("runId", run.getId()).put("scope", run.getScope().name())
					.put("alreadyRunning", alreadyRunning).toString());
		} catch (SyncNotConnectedException e) {
			// not 5002: the screen treats that code as an expired laptop session and logs the user out
			response.setError(OutputResponse.GENERIC_FAILURE, e.getMessage());
		} catch (IllegalArgumentException e) {
			response.setError(OutputResponse.GENERIC_FAILURE, "Invalid request: " + e.getMessage());
		} catch (Exception e) {
			logger.error("Error while starting data sync : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Central connection, what is waiting, the active run with its sections, and the last run")
	@GetMapping(value = "/status")
	public String status() {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(syncJobService.status().put("auto", connectivityMonitor.status()).toString());
		} catch (Exception e) {
			logger.error("Error while reading data sync status : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Short data sync status for the header indicator")
	@GetMapping(value = "/summary")
	public String summary() {
		OutputResponse response = new OutputResponse();
		try {
			JSONObject auto = connectivityMonitor.status();
			response.setResponse(syncJobService.summary().put("autoEnabled", auto.get("enabled"))
					.put("online", auto.get("online")).toString());
		} catch (Exception e) {
			logger.error("Error while reading data sync summary : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "The latest data sync runs, newest first")
	@GetMapping(value = "/runs")
	public String runs(@RequestParam(value = "limit", defaultValue = "10") int limit) {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(
					new JSONObject().put("runs", syncJobService.history(Math.min(Math.max(limit, 1), 50))).toString());
		} catch (Exception e) {
			logger.error("Error while reading data sync runs : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "One data sync run with its sections and tables")
	@GetMapping(value = "/runs/{id}")
	public String run(@PathVariable("id") long id) {
		OutputResponse response = new OutputResponse();
		try {
			JSONObject run = syncJobService.run(id);
			if (run == null)
				response.setError(OutputResponse.GENERIC_FAILURE, "Sync run " + id + " not found");
			else
				response.setResponse(run.toString());
		} catch (Exception e) {
			logger.error("Error while reading data sync run : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Records and documents that did not go through, per table and reason")
	@GetMapping(value = "/attention")
	public String attention() {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(
					new JSONObject().put("records", new JSONArray(dataSyncRepository.getSyncFailures()))
							.put("documents", new JSONArray(diagnosticDocumentRepository.getDocumentFailures()))
							.toString());
		} catch (Exception e) {
			logger.error("Error while reading rejected records : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Stop the active data sync run after the batch it is sending")
	@PostMapping(value = "/cancel")
	public String cancel() {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(new JSONObject().put("cancelled", syncJobService.cancel()).toString());
		} catch (Exception e) {
			logger.error("Error while stopping data sync : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}
}
