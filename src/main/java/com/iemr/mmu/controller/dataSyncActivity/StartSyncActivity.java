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

import java.util.Map;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.google.gson.Gson;
import com.iemr.mmu.service.benid.BenIdAutoTopUpService;
import com.iemr.mmu.service.dataSyncActivity.DownSyncDataFromServerImpl;
import com.iemr.mmu.service.dataSyncActivity.DownloadDataFromServerImpl;
import com.iemr.mmu.service.dataSyncActivity.DownloadDataFromServerTransactionalImpl;
import com.iemr.mmu.service.dataSyncActivity.UploadDataToServerImpl;
import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncActivity.job.ConnectivityMonitor;
import com.iemr.mmu.service.dataSyncActivity.job.LegacyUploadResponse;
import com.iemr.mmu.service.dataSyncActivity.job.SyncAlreadyRunningException;
import com.iemr.mmu.service.dataSyncActivity.job.SyncJobService;
import com.iemr.mmu.service.dataSyncActivity.job.SyncNotConnectedException;
import com.iemr.mmu.service.dataSyncActivity.job.SyncRun;
import com.iemr.mmu.service.dataSyncLayerCentral.DiagnosticDocumentFetchService;
import com.iemr.mmu.utils.CookieUtil;
import com.iemr.mmu.utils.response.OutputResponse;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;

/***
 * @purpose Class used for data sync from van-to-server & server-to-van
 */
@RestController
@RequestMapping(value = "/dataSyncActivity", headers = "Authorization", consumes = "application/json", produces = "application/json")
@PreAuthorize("hasRole('DATASYNC') || hasRole('DATA_SYNC') ")
public class StartSyncActivity {
	private Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	@Autowired
	private UploadDataToServerImpl uploadDataToServerImpl;
	@Autowired
	private DownloadDataFromServerImpl downloadDataFromServerImpl;
	@Autowired
	private DownloadDataFromServerTransactionalImpl downloadDataFromServerTransactionalImpl;
	@Autowired
	private DiagnosticDocumentFetchService diagnosticDocumentFetchService;
	@Autowired
	private DownSyncDataFromServerImpl downSyncDataFromServerImpl;

	@Autowired
	private BenIdAutoTopUpService benIdAutoTopUpService;

	@Autowired
	private ConnectivityMonitor connectivityMonitor;
	@Autowired
	private DataSyncRepository dataSyncRepository;
	@Autowired
	private SyncJobService syncJobService;

	private static final String GROUP_ID = "groupID";
	private static final String PROVIDER_SERVICE_MAP_ID = "providerServiceMapID";

	@Operation(summary = "Start data sync from van to Server")
	@PostMapping(value = { "/van-to-server" })
	public String dataSyncToServer(@RequestBody String requestOBJ,
			@RequestHeader(value = "Authorization") String authorization,
			@RequestHeader(value = "ServerAuthorization") String serverAuthorization, HttpServletRequest request) {
		OutputResponse response = new OutputResponse();
		try {
			String jwtToken = CookieUtil.getJwtTokenFromCookie(request);

			JSONObject obj = new JSONObject(requestOBJ);
			if (obj.has("user") && obj.get("user") != null && obj.has("vanID") && obj.get("vanID") != null) {
				// the upload runs as a sync job; this call waits for it and answers in the old shape
				SyncRun run = syncJobService.startAndWait(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL,
						obj.getString("user"), obj.getInt("vanID"), serverAuthorization);
				if (run.getOutcome() == SyncRun.Outcome.SUCCESS || run.getOutcome() == SyncRun.Outcome.PARTIAL)
					response.setResponse(LegacyUploadResponse.from(run));
				else
					response.setError(5000, run.getMessage() != null ? run.getMessage() : "Data sync did not finish");
				// internet is up right now: top up the BenID pool if it is low
				benIdAutoTopUpService.triggerNow();
			} else {
				response.setError(5000, "Invalid request, Either of groupID or user is invalid or null");
			}
		} catch (SyncAlreadyRunningException e) {
			response.setError(OutputResponse.CONFLICT, e.getMessage());
		} catch (SyncNotConnectedException e) {
			response.setError(OutputResponse.GENERIC_FAILURE, e.getMessage());
		} catch (InterruptedException e) {
			// the service is shutting down while this request waits for its run
			Thread.currentThread().interrupt();
			response.setError(OutputResponse.GENERIC_FAILURE, "Data sync was interrupted");
		} catch (Exception e) {
			logger.error("Error in data sync : " + e);
			response.setError(e);
		}
		return response.toStringWithSerialization();
	}

	@Operation(summary = "Push pending diagnostic documents (docsProcessed='N') to the further central server, in batches")
	@PostMapping(value = { "/diagnostic-documents-to-server" })
	public String diagnosticDocumentsToServer(@RequestHeader(value = "Authorization") String authorization,
			@RequestHeader(value = "ServerAuthorization") String serverAuthorization,
			@RequestParam(required = false) Long villageId) {
		OutputResponse response = new OutputResponse();
		try {
			// documents go up as the first step of a sync job (the records follow in the same run); this call
			// waits for the run and answers for the documents in the old shape
			SyncRun run = syncJobService.startAndWait(SyncRun.Scope.UPLOAD, SyncRun.Trigger.MANUAL, null, null,
					serverAuthorization);
			if (run.getOutcome() == SyncRun.Outcome.SUCCESS || run.getOutcome() == SyncRun.Outcome.PARTIAL)
				response.setResponse(LegacyUploadResponse.documents(run));
			else
				response.setError(5000, run.getMessage() != null ? run.getMessage() : "Data sync did not finish");
		} catch (SyncAlreadyRunningException e) {
			response.setError(OutputResponse.CONFLICT, e.getMessage());
		} catch (SyncNotConnectedException e) {
			response.setError(OutputResponse.GENERIC_FAILURE, e.getMessage());
		} catch (InterruptedException e) {
			// the service is shutting down while this request waits for its run
			Thread.currentThread().interrupt();
			response.setError(OutputResponse.GENERIC_FAILURE, "Data sync was interrupted");
		} catch (Exception e) {
			logger.error("Error in diagnostic document push : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Fetch a short-lived download URL for the latest successfully-pushed diagnostic document matching a beneficiary+documentType, from this van's own local record")
	@GetMapping(value = { "/diagnostic-documents/download" })
	public String diagnosticDocumentDownloadUrl(@RequestParam Long beneficiaryId, @RequestParam String documentType,
			@RequestHeader(value = "Authorization") String authorization) {
		OutputResponse response = new OutputResponse();
		try {
			Map<String, Object> download = diagnosticDocumentFetchService.getLatestDocumentDownload(beneficiaryId,
					documentType);
			if (download != null)
				response.setResponse(new Gson().toJson(download));
			else
				response.setError(5000, "No pushed document found for beneficiaryId=" + beneficiaryId
						+ ", documentType=" + documentType);
		} catch (Exception e) {
			logger.error("Error fetching diagnostic document download URL : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Get data sync group details")
	@GetMapping(value = { "/getSyncGroupDetails" })
	public String getSyncGroupDetails() {
		OutputResponse response = new OutputResponse();
		try {
			String s = uploadDataToServerImpl.getDataSyncGroupDetails();
			if (s != null)
				response.setResponse(s);
			else
				response.setError(5000, "Error in getting data sync group details");
		} catch (Exception e) {
			logger.error("Error in getting data sync group details : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	/**
	 * @return Masters download in van from central server
	 */
	@Operation(summary = "Data sync master download")
	@PostMapping(value = { "/startMasterDownload" })
	public String startMasterDownload(@RequestBody String requestOBJ,
			@RequestHeader(value = "Authorization") String authorization,
			@RequestHeader	(value = "ServerAuthorization") String serverAuthorization, HttpServletRequest request) {
		OutputResponse response = new OutputResponse();
		try {

			String jwtToken = CookieUtil.getJwtTokenFromCookie(request);


			JSONObject obj = new JSONObject(requestOBJ);
			if (obj.has("vanID") && obj.get("vanID") != null && obj.has(PROVIDER_SERVICE_MAP_ID)
					&& obj.get(PROVIDER_SERVICE_MAP_ID) != null) {
				String s = downloadDataFromServerImpl.downloadMasterDataFromServer(serverAuthorization,jwtToken,
						obj.getInt("vanID"), obj.getInt(PROVIDER_SERVICE_MAP_ID));
				if (s != null) {
					if (s.equalsIgnoreCase("inProgress"))
						response.setError(5000,
								"Download is already in progress from different device, kindly wait to finish this");
					else {
						response.setResponse(s);
						// internet is up right now: top up the BenID pool if it is low
						benIdAutoTopUpService.triggerNow();
					}
				} else
					response.setError(5000, s);
			} else {
				response.setError(5000,
						"vanID / providerServiceMapID or both are missing," + " Kindly contact the administrator.");
			}

		} catch (Exception e) {
			logger.error("Error in Master data Download : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Automatic data sync status and the rows central rejected on upload")
	@GetMapping(value = { "/autoSyncStatus" })
	public String autoSyncStatus() {
		OutputResponse response = new OutputResponse();
		try {
			// old shape of this call, for a Data Sync screen that still reads it; the new screen reads /sync/status
			response.setResponse(LegacyUploadResponse.autoStatus(connectivityMonitor.isAutoEnabled(),
					syncJobService.isRunning(), syncJobService.getLastRun(), dataSyncRepository.getSyncFailures())
					.toString());
		} catch (Exception e) {
			logger.error("Error while getting automatic sync status : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Data sync master download progress check")
	@GetMapping(value = { "/checkMastersDownloadProgress" })
	public String checkMastersDownloadProgress() {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(new Gson().toJson(downloadDataFromServerImpl.getDownloadStatus()));
		} catch (Exception e) {
			logger.error("Error in Master data Download progress check : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Get van details for master download")
	@GetMapping(value = { "/getVanDetailsForMasterDownload" })
	public String getVanDetailsForMasterDownload() {
		OutputResponse response = new OutputResponse();
		try {
			String s = downloadDataFromServerImpl.getVanDetailsForMasterDownload();
			if (s != null)
				response.setResponse(s);
			else
				response.setError(5000, "Error while getting van details.");
		} catch (Exception e) {
			logger.error("Error while getting van details : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Call central API to generate beneficiary id and import to local")
	@PostMapping(value = { "/callCentralAPIToGenerateBenIDAndimportToLocal" })
	public String callCentralAPIToGenerateBenIDAndimportToLocal(@RequestBody String requestOBJ,
			@RequestHeader(value = "Authorization") String authorization,
			@RequestHeader(value = "ServerAuthorization") String serverAuthorization, HttpServletRequest request) {
		OutputResponse response = new OutputResponse();
		try {
			String jwtToken = CookieUtil.getJwtTokenFromCookie(request);
			logger.info("Authorization from controller="+ authorization);

			int i = downloadDataFromServerImpl.callCentralAPIToGenerateBenIDAndimportToLocal(requestOBJ, authorization,
					serverAuthorization, jwtToken);
			if (i == 0) {
				response.setError(5000, "Error while generating UNIQUE_ID at central server");
			} else {
				if (i == 1) {
					response.setError(5000, "UNIQUE_ID generated successfully, but error while importing to local");
				} else if (i == 2)
					response.setResponse("UNIQUE_ID generated and imported successfully");
			}
		} catch (Exception e) {
			logger.error("Error while getting van details : " + e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Call central API to download transaction data to local")
	@PostMapping(value = { "/downloadTransactionToLocal" })
	public String downloadTransactionToLocal(@RequestBody String requestOBJ,
			@RequestHeader(value = "ServerAuthorization") String serverAuthorization, HttpServletRequest request) {
		OutputResponse response = new OutputResponse();
		try {
			String jwtToken = CookieUtil.getJwtTokenFromCookie(request);
			JSONObject obj = new JSONObject(requestOBJ);
			if (obj.has("vanID") && obj.get("vanID") != null) {
				int i = downloadDataFromServerTransactionalImpl.downloadTransactionalData(obj.getInt("vanID"),
						serverAuthorization, jwtToken);

				if (i > 0)
					response.setResponse("Success");
				else
					response.setError(5000, "Issue in download. Please contact administrator");
			}
		} catch (Exception e) {
			logger.error("Error while downloading inventory transaction data : " + e);
			response.setError(e);
		}
		return response.toString();
	}


	@Operation(summary = "Start the down-sync of masters & transactional data from central to local")
	@PostMapping(value = { "/startDownSync" })
	public String startDownSync(@RequestBody String requestOBJ,
			@RequestHeader(value = "Authorization") String authorization,
			@RequestHeader(value = "ServerAuthorization") String serverAuthorization, HttpServletRequest request) {
		OutputResponse response = new OutputResponse();
		try {
			String jwtToken = CookieUtil.getJwtTokenFromCookie(request);

			if (serverAuthorization == null || serverAuthorization.trim().isEmpty()) {
				logger.error("Down-sync : ServerAuthorization is empty - do the data sync server login first");
				response.setError(5000,
						"Server authorization is missing. Kindly do the data sync server login and try again.");
				return response.toString();
			}
			logger.info("Down-sync : ServerAuthorization received, length {}", serverAuthorization.trim().length());

			JSONObject obj = new JSONObject(requestOBJ);
			if (obj.has("vanID") && obj.get("vanID") != null) {
				Integer providerServiceMapID = obj.has(PROVIDER_SERVICE_MAP_ID) && !obj.isNull(PROVIDER_SERVICE_MAP_ID)
						? obj.getInt(PROVIDER_SERVICE_MAP_ID)
						: null;

				String s = downSyncDataFromServerImpl.startDownSync(serverAuthorization, jwtToken, obj.getInt("vanID"),
						providerServiceMapID);

				if (s != null && s.equalsIgnoreCase("inProgress")) {
					response.setError(5000, "Down-sync is already in progress, kindly wait for it to finish");
				} else {
					response.setResponse(new Gson().toJson(downSyncDataFromServerImpl.getDownSyncStatus()));
				}
			} else {
				response.setError(5000, "vanID is missing, Kindly contact the administrator.");
			}
		} catch (Exception e) {
			logger.error("Error in down-sync : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

	@Operation(summary = "Down-sync progress check")
	@GetMapping(value = { "/checkDownSyncProgress" })
	public String checkDownSyncProgress() {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(new Gson().toJson(downSyncDataFromServerImpl.getDownSyncStatus()));
		} catch (Exception e) {
			logger.error("Error in down-sync progress check : {}", e.getMessage(), e);
			response.setError(e);
		}
		return response.toString();
	}

}
