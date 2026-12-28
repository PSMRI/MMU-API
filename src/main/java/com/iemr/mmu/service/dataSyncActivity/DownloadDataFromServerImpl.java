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

import java.math.BigInteger;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.iemr.mmu.service.dataSyncActivity.job.CentralTimeouts;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import com.google.gson.Gson;
import com.iemr.mmu.data.syncActivity_syncLayer.MasterDownloadDataDigester;
import com.iemr.mmu.service.benid.BenIdAutoTopUpService;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncDownloadMaster;
import com.iemr.mmu.data.syncActivity_syncLayer.TempVan;
import com.iemr.mmu.repo.syncActivity_syncLayer.SyncDownloadMasterRepo;
import com.iemr.mmu.repo.syncActivity_syncLayer.TempVanRepo;
import com.iemr.mmu.utils.CookieUtil;
import com.iemr.mmu.utils.RestTemplateUtil;
import com.iemr.mmu.utils.mapper.InputMapper;

	@Service
	@PropertySource("classpath:application.properties")
	public class DownloadDataFromServerImpl implements DownloadDataFromServer {
		private Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());
		// rest URLs from server to download master data for van
		@Value("${dataSyncDownloadUrl}")
		private String dataSyncDownloadUrl;
		// StopTB camp laptop (laptops are set up from copied databases); other MMU deployments keep standard behaviour
		@Value("${stoptb.enforce.vanid:false}")
		private boolean stopTBLaptop;
		@Autowired
		private SyncDownloadMasterRepo syncDownloadMasterRepo;
		@Autowired
		private DataSyncRepository dataSyncRepository;
		@Autowired
		private TempVanRepo tempVanRepo;
		@Autowired
		private CookieUtil cookieUtil;
		@Autowired
		private UserMasterDownloadService userMasterDownloadService;
		// set when the running download gave users of this laptop another ID (STOP-966)
		private volatile boolean userIdsChanged;

		// ben gen URL
		@Value("${benGenUrlCentral}")
		private String benGenUrlCentral;

		// ben import URL
		@Value("${benImportUrlLocal}")
		private String benImportUrlLocal;

		private static int progressCounter = 0;
		private static int totalCounter = 0;
		private static StringBuilder failedMasters;
		// master table to the reason somebody has to look at (STOP-966)
		private static final Map<String, String> failedReasons = new ConcurrentHashMap<>();
		// what somebody has to do although the download went on (STOP-966)
		private static final List<String> warnings = new CopyOnWriteArrayList<>();


	//	private static int successCounter;
		private static int failedCounter;
	//	private static int downloadProgress;


		/**
		 * 
		 * @return
		 * @throws Exception
		 *             Masters download in van from central server
		 */
		public String downloadMasterDataFromServer(String ServerAuthorization, String jwtToken, Integer vanID, Integer psmID)
				throws Exception {
			return downloadMasterDataFromServer(ServerAuthorization, jwtToken, vanID, psmID, null);
		}

		/**
		 * Synchronized: two starts at the same time would both pass the check and share their counters and reasons.
		 *
		 * @param onlyTables master tables to download (case-insensitive), or null for all of m_downloadmastertable
		 */
		public synchronized String downloadMasterDataFromServer(String ServerAuthorization, String jwtToken, Integer vanID,
				Integer psmID, Set<String> onlyTables) throws Exception {

			if (totalCounter != progressCounter) {
				return "inProgress";
			} 

			String successFlag = " Master download started ";

			ArrayList<SyncDownloadMaster> downloadMasterList = syncDownloadMasterRepo.getDownloadTables();
			if (onlyTables != null && downloadMasterList != null) {
				downloadMasterList.removeIf(t -> t.getTableName() == null
						|| !onlyTables.contains(t.getTableName().toLowerCase()));
			}

			if (stopTBLaptop && downloadMasterList != null)
				usersBeforeTheirMappings(downloadMasterList);
			userIdsChanged = false;

			totalCounter = downloadMasterList.size();
			progressCounter = 0;

			failedMasters = new StringBuilder();
			failedReasons.clear();
			warnings.clear();
	//		successCounter = 0;
			failedCounter = 0;

			final ExecutorService threadPool = Executors.newFixedThreadPool(3);
			threadPool.submit(new Callable<String>() {
				@Override
				public String call() {
					boolean usersFailed = false;

					if (downloadMasterList != null && downloadMasterList.size() > 0) {
						for (SyncDownloadMaster table : downloadMasterList) {
		try {
			table.setVanID(vanID);
			table.setProviderServiceMapID(psmID);
							boolean storesUserId = UserMasterDownloadService.storesUserId(table.getTableName(),
									table.getVanColumnName());
							// a role or camp of a central user must not land on the local user who still has that ID
							if (usersFailed && storesUserId)
								throw new IllegalStateException("the user master was not downloaded");
							if (userIdsChanged && storesUserId)
								table.setLastDownloadDate(null);
							if (stopTBLaptop && isUserMaster(table))
								usersFailed = true; // until it is saved

							int i = downloadDataFromServer(table, ServerAuthorization, jwtToken);
							if (i > 0) {
								// successCounter++;
								if (isUserMaster(table))
									usersFailed = false;
							} else {
								failedCounter++;
								failedMasters.append(table.getTableName() + " | ");
								logger.error(
										"Download failed for " + table.getSchemaName() + "." + table.getTableName());
							}
						} catch (Exception e) {
							if (e instanceof UserMasterRejectedException)
								failedReasons.put(table.getTableName(), e.getMessage());
							failedCounter++;
							failedMasters.append(table.getTableName() + " | ");
							logger.error("Download failed for " + table.getSchemaName() + "." + table.getTableName()
									+ ". Exception : " + e);
						}

						progressCounter++;
					}
				}
				return "Master download completed";
			}

			});

			// if (downloadMasterList != null && downloadMasterList.size() > 0) {
			// for (SyncDownloadMaster table : downloadMasterList) {
			// try {
			// table.setVanID(vanID);
			// table.setProviderServiceMapID(psmID);
			//
			// int i = downloadDataFromServer(table, ServerAuthorization);
			// if (i > 0) {
			// successCounter++;
			// } else {
			// failedCounter++;
			// failedMasters.append(table.getTableName() + " | ");
			// logger.error("Download failed for " + table.getSchemaName() + "." +
			// table.getTableName());
			// }
			// } catch (Exception e) {
			// failedCounter++;
			// failedMasters.append(table.getTableName() + " | ");
			// logger.error("Download failed for " + table.getSchemaName() + "." +
			// table.getTableName()
			// + ". Exception : " + e);
			// }
			//
			// progressCounter++;
			// }
			// }
			return successFlag;
		}

		private int downloadDataFromServer(SyncDownloadMaster syncDownloadMaster,String ServerAuthorization, String jwtToken)
				throws Exception {
			int successFlag = 0;
			if (stopTBLaptop)
				fullDownloadForLineAndVanMasters(syncDownloadMaster);
			// initializing RestTemplate
			RestTemplate restTemplate = CentralTimeouts.apply(new RestTemplate());
			// Provide the required second argument, e.g., an empty string or appropriate authorization token
			HttpEntity<Object> request = RestTemplateUtil.createRequestEntity(syncDownloadMaster, ServerAuthorization, "datasync");
			// Call rest-template to call API to download master data for given table
			ResponseEntity<String> response = restTemplate.exchange(dataSyncDownloadUrl, HttpMethod.POST, request,
					String.class);

			// Check if API call is success
		if (response != null && response.hasBody()) {
			JSONObject obj = new JSONObject(response.getBody());
			if (obj != null && obj.has("data") && obj.has("statusCode") && obj.getInt("statusCode") == 200) {
				// JSONArray dataList = obj.getJSONArray("data");
				// Consume the response from API in master data digester
				MasterDownloadDataDigester masterDownloadDataDigester = InputMapper.gson().fromJson(response.getBody(),
						MasterDownloadDataDigester.class);
				if (masterDownloadDataDigester != null) {
					int i = updateMastersWithLatestData(masterDownloadDataDigester, syncDownloadMaster);
					if (i > 0)
						successFlag = 1;
				} else {
					// error in parsing response data
				}
			} else {
				// error in API call
			}
		} else {
			// response is null or not valid
		}
		return successFlag;
	}

	/**
	 * StopTB laptops only. Service-line (P) and van (V) masters - hubs, vans, service points, stores, items, item-store mapping, roles -
	 * are always downloaded in full for this van's line: they are small, and a laptop set up from a copied database
	 * can carry download dates newer than central rows it never received (missing hub -> its vans fail on the
	 * foreign key). Rows are inserted/updated by ID, so repeating them is harmless. Masters shared by all lines (A,
	 * e.g. 661k villages) stay incremental.
	 */
	static void fullDownloadForLineAndVanMasters(SyncDownloadMaster table) {
		if ("P".equalsIgnoreCase(table.getMasterType()) || "V".equalsIgnoreCase(table.getMasterType()))
			table.setLastDownloadDate(null);
		// STOP-966: all users are needed to tell which users of this laptop central does not have, and all roles to
		// tell which of them were made on this laptop
		if (isUserMaster(table) || UserMasterDownloadService.ROLE_MAPPING_TABLE.equalsIgnoreCase(table.getTableName()))
			table.setLastDownloadDate(null);
	}

	private static boolean isUserMaster(SyncDownloadMaster table) {
		return UserMasterDownloadService.USER_TABLE.equalsIgnoreCase(table.getTableName());
	}

	/** Moves the tables that store a user ID behind m_user, so they are saved when the user IDs are right. */
	static void usersBeforeTheirMappings(List<SyncDownloadMaster> tables) {
		int users = -1;
		for (int n = 0; n < tables.size(); n++)
			if (isUserMaster(tables.get(n)))
				users = n;
		if (users < 0)
			return;
		List<SyncDownloadMaster> before = new ArrayList<>();
		List<SyncDownloadMaster> after = new ArrayList<>();
		for (SyncDownloadMaster table : tables.subList(0, users))
			(UserMasterDownloadService.storesUserId(table.getTableName(), table.getVanColumnName()) ? after : before)
					.add(table);
		before.add(tables.get(users));
		before.addAll(after);
		before.addAll(tables.subList(users + 1, tables.size()));
		tables.clear();
		tables.addAll(before);
	}

	private int updateMastersWithLatestData(MasterDownloadDataDigester masterDownloadDataDigester,
			SyncDownloadMaster syncDownloadMaster) throws Exception {
		int successFlag = 0;
		// get master data in required format
		List<Object[]> masterDataList = getMasterDataInFormatToInsertToDB(masterDownloadDataDigester);
		if (stopTBLaptop && isUserMaster(syncDownloadMaster)) {
			// the other types send only the users of a van or service line
			if (!"A".equalsIgnoreCase(syncDownloadMaster.getMasterType()))
				throw new UserMasterRejectedException(
						"The user list of central is not complete: the user master must have MasterType A");
			UserMasterDownloadService.Result result = userMasterDownloadService.saveCentralUsers(
					syncDownloadMaster.getVanColumnName(), masterDataList, syncDownloadMaster.getVanID());
			userIdsChanged = result.userIdsChanged();
			warnings.addAll(result.warnings());
			return syncDownloadMasterRepo.updateTableSyncDownloadMasterForLastDownloadDate(
					syncDownloadMaster.getDownloadMasterTableID()) > 0 ? 1 : 0;
		}
		// get query to insert/update data in local db
		String query = getQueryToInsertUpdateMasterInLocalDB(syncDownloadMaster);

		if (masterDataList != null && query != null) {
			boolean roleMappings = stopTBLaptop && UserMasterDownloadService.ROLE_MAPPING_TABLE
					.equalsIgnoreCase(syncDownloadMaster.getTableName());
			int[] i = roleMappings
					? userMasterDownloadService.saveRoleMappings(syncDownloadMaster.getVanColumnName(), masterDataList, query)
					: dataSyncRepository.updateLatestMasterInLocal(query, masterDataList);
			if (i.length == masterDataList.size()) {
				int j = syncDownloadMasterRepo.updateTableSyncDownloadMasterForLastDownloadDate(
						syncDownloadMaster.getDownloadMasterTableID());
				if (j > 0)
					successFlag = 1;
			}
		}

		return successFlag;
	}

	private String getQueryToInsertUpdateMasterInLocalDB(SyncDownloadMaster syncDownloadMaster) {
		String[] columnsArr = null;
		if (syncDownloadMaster != null && syncDownloadMaster.getVanColumnName() != null)
			columnsArr = syncDownloadMaster.getVanColumnName().split(",");

		StringBuilder preparedStatementSetter = new StringBuilder();
		StringBuilder updateStatement = new StringBuilder();

		// temp code pointing to diff target schema
		// syncDownloadMaster.setSchemaName("db_iemr_sync");

		if (columnsArr != null && columnsArr.length > 0) {
			int index = 0;
			for (String column : columnsArr) {
				if (index == columnsArr.length - 1) {
					preparedStatementSetter.append(" ? ");
					updateStatement.append(column + "=VALUES(" + column + ")");
				} else {
					preparedStatementSetter.append(" ?, ");
					updateStatement.append(column + "=VALUES(" + column + "),");
				}
				index++;
			}
		}

	
		String query = "";
		if (syncDownloadMaster != null)
			query = " INSERT INTO " + syncDownloadMaster.getSchemaName() + "." + syncDownloadMaster.getTableName()
					+ "( " + syncDownloadMaster.getVanColumnName() + ") VALUES ( " + preparedStatementSetter
					+ " ) ON DUPLICATE KEY UPDATE " + updateStatement;


		return query;
	}

	private List<Object[]> getMasterDataInFormatToInsertToDB(MasterDownloadDataDigester masterDownloadDataDigester) {
		// get master data in the form of list of map of string & object
		List<Map<String, Object>> masterList = masterDownloadDataDigester.getData();
		// master data 'list of object array'
		List<Object[]> masterDataList = new ArrayList<>();

		Object[] objArr;

		int pointer;
		for (Map<String, Object> map : masterList) {
			pointer = 0;
			objArr = new Object[map.size()];
			for (Map.Entry<String, Object> entry : map.entrySet()) {
				if (entry.getValue() != null) {
					if (String.valueOf(entry.getValue()).equalsIgnoreCase("false")
							|| String.valueOf(entry.getValue()).equalsIgnoreCase("true"))
						objArr[pointer] = entry.getValue();
					else {
						if(pointer==0) {
							DecimalFormat decimalFormat = new DecimalFormat("#");
							objArr[pointer] = decimalFormat.format(entry.getValue());
						}else {
							objArr[pointer] = String.valueOf(entry.getValue());
						}
					}
				} else
					objArr[pointer] = entry.getValue();

				pointer++;
			}
			masterDataList.add(objArr);
		}

		return masterDataList;
	}

	public String getVanDetailsForMasterDownload() throws Exception {
		List<TempVan> dataSyncGroupList = tempVanRepo.getVanID();
		if (dataSyncGroupList != null && dataSyncGroupList.size() == 1) {
			return new Gson().toJson(dataSyncGroupList.get(0));
		} else {
			throw new Exception("There are more than 1 van available. Kindly contact the administrator.");
		}
	}
	
	/** Master download counters for the sync job: tables to download, tables done, tables that failed. */
	public static int[] getDownloadCounts() {
		return new int[] { totalCounter, progressCounter, failedCounter };
	}

	/** Why masters were rejected; empty when none was. */
	public static String getRejectionReasons() {
		return String.join("; ", failedReasons.values());
	}

	/** What somebody has to do although the download went on; empty when nothing. */
	public static String getWarningsText() {
		return String.join("; ", warnings);
	}

	public static String getFailedMasterNames() {
		return failedMasters == null ? "" : failedMasters.toString();
	}

	public Map<String, Object> getDownloadStatus() {
		Map<String, Object> resultMap = new HashMap<>();
		resultMap.put("percentage", Math
				.floor(((DownloadDataFromServerImpl.progressCounter * 100) / DownloadDataFromServerImpl.totalCounter)));
		resultMap.put("failedMasterCount", DownloadDataFromServerImpl.failedCounter);
		resultMap.put("failedMasters", DownloadDataFromServerImpl.failedMasters);
		resultMap.put("failedReasons", DownloadDataFromServerImpl.failedReasons);
		resultMap.put("warnings", DownloadDataFromServerImpl.warnings);

		return resultMap;
	}


	public int callCentralAPIToGenerateBenIDAndimportToLocal(String requestOBJ, String Authorization,
			String ServerAuthorization, String token) throws Exception {
		int i = 0, i1 = 0;
		// never run together with the automatic top-up, so the same IDs are not requested twice
		if (!BenIdAutoTopUpService.GENERATION_LOCK.tryLock(2, TimeUnit.MINUTES)) {
			throw new Exception("BenID generation is already running, please try again in a few minutes");
		}
		try{
			JSONObject originalRequest = new JSONObject(requestOBJ);
        BigInteger vanID = null;
        if (originalRequest.has("vanID")) {
            vanID = originalRequest.getBigInteger("vanID");
        }
        logger.info("Extracted vanID from original request: " + vanID);

		// Rest template
		RestTemplate restTemplate = CentralTimeouts.apply(new RestTemplate());
		HttpEntity<Object> request = RestTemplateUtil.createRequestEntity(requestOBJ, ServerAuthorization,"datasync");
		logger.info("request obj check="+requestOBJ);
		// Call rest-template to call central API to generate UNIQUE ID at central
		ResponseEntity<String> response = restTemplate.exchange(benGenUrlCentral, HttpMethod.POST, request,
				String.class);
		logger.info("Authorization before calling local api="+Authorization);
		logger.info("Import url="+benImportUrlLocal);
		logger.info("Response from benGenUrlCentral: " + response.getBody());
		if (response != null && response.hasBody()) {
			JSONObject obj = new JSONObject(response.getBody());
			if (obj != null && obj.has("data") && obj.has("statusCode") && obj.getInt("statusCode") == 200) {
				// Consume the response from API and call local identity api to save data
				// Inject vanID into each element since central response doesn't include it
				org.json.JSONArray dataArray = obj.getJSONArray("data");
				for (int k = 0; k < dataArray.length(); k++) {
					dataArray.getJSONObject(k).put("vanID", vanID);
				}
				String localImportPayload = dataArray.toString();

		logger.info("Authorization: " + Authorization);
		logger.info("ServerAuthorization: " + ServerAuthorization);
		logger.info("Payload to local import: " + localImportPayload);

				HttpEntity<Object> request1 = RestTemplateUtil.createRequestEntity(localImportPayload, Authorization, token);
				i = 1;
				logger.info("Request to benImporturllocal: " + request1);
				ResponseEntity<String> response1 = restTemplate.exchange(benImportUrlLocal, HttpMethod.POST, request1,
						String.class);
				logger.info("Response from benImportUrlLocal: " + response1);
				if (response1 != null && response1.hasBody()) {
					JSONObject obj1 = new JSONObject(response1.getBody());
					if (obj1 != null && obj1.has("data") && obj1.has("statusCode")
							&& obj1.getInt("statusCode") == 200) {
						i = 2;
					}
				}

					}
			}
		} catch (Exception e) {
			logger.error("Error while generating catch UNIQUE_ID at central server: " + e.getMessage());
			throw new Exception("Error while generating catch UNIQUE_ID at central server: " + e.getMessage());
		} finally {
			BenIdAutoTopUpService.GENERATION_LOCK.unlock();
		}
			return i;
		}
	}
