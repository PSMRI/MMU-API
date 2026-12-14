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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.iemr.mmu.data.syncActivity_syncLayer.DataSyncGroups;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncUtilityClass;
import com.iemr.mmu.repo.login.MasterVanRepo;
import com.iemr.mmu.repo.syncActivity_syncLayer.DataSyncGroupsRepo;
import com.iemr.mmu.repo.syncActivity_syncLayer.SyncUtilityClassRepo;
import com.iemr.mmu.utils.CookieUtil;
import com.iemr.mmu.utils.RestTemplateUtil;

import jakarta.servlet.http.HttpServletRequest;

/***
 * 
 * @author NE298657
 * @date 16-08-2018
 * @purpose "This service is user for data sync activity from van side. Means
 *          taking unprocessed data from van and sync to server and based on
 *          success or failure update local tables processed flag"
 *
 */
@Service
@PropertySource("classpath:application.properties")
public class UploadDataToServerImpl implements UploadDataToServer {
    private Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());
    // rest URLs from server to consume local van data and to sync to DB server
    @Value("${dataSyncUploadUrl}")
    private String dataSyncUploadUrl;

    @Value("${BATCH_SIZE}")
    private int BATCH_SIZE;

    // StopTB camp laptop: a table configured in several sync groups is uploaded only by its last group (see
    // skipTablesUploadedByLaterGroup)
    @Value("${stoptb.enforce.vanid:false}")
    private boolean stopTBLaptop;

    @Autowired
    private DataSyncRepository dataSyncRepository;
    @Autowired
    private DataSyncGroupsRepo dataSyncGroupsRepo;
    @Autowired
    private MasterVanRepo masterVanRepo;

    @Autowired
    private SyncUtilityClassRepo syncutilityClassRepo;
    @Autowired
    private CookieUtil cookieUtil;
    boolean criticalTableFailure = false; // Add this flag

    // held for the whole upload; shared by the Data Sync button and the automatic upload
    private final ReentrantLock uploadLock = new ReentrantLock();

    /**
     * 
     * @param groupName
     * @param Authorization
     * @return
     */
    public String getDataToSyncToServer(int vanID, String user, String Authorization, String token) throws Exception {
        // one upload at a time: a second upload started while the first is still running (double click, second
        // tab, retry of a slow request, automatic upload) reads the same unprocessed rows, and central inserts
        // each of them twice
        if (!uploadLock.tryLock()) {
            logger.warn("Upload for vanID {} requested by {} while another upload is running - rejected", vanID,
                    user);
            throw new UploadInProgressException();
        }
        try {
            return syncIntercepter(vanID, user, Authorization, token);
        } finally {
            uploadLock.unlock();
        }
    }

    public boolean isUploadInProgress() {
        return uploadLock.isLocked();
    }

    /**
     * 
     * @param Authorization
     * @return
     */
    public String syncIntercepter(int vanID, String user, String Authorization, String token) throws Exception {
        // sync activity trigger
        String serverAcknowledgement = startDataSync(vanID, user, Authorization, token);
        return serverAcknowledgement;
    }

    /**
     * Enhanced startDataSync method with table-level and group-level tracking
     * 
     * @param syncTableDetailsIDs
     * @param Authorization
     * @return
     */

    private String startDataSync(int vanID, String user, String Authorization, String token) throws Exception {
        String serverAcknowledgement = null;
        List<Map<String, Object>> responseStatus = new ArrayList<>();
        ObjectMapper objectMapper = new ObjectMapper();

        // fetch group masters
        List<DataSyncGroups> dataSyncGroupList = dataSyncGroupsRepo.findByDeleted(false);
        logger.debug("Fetched DataSyncGroups: {}",
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(dataSyncGroupList));

        for (DataSyncGroups dataSyncGroups : dataSyncGroupList) {
            int groupId = dataSyncGroups.getSyncTableGroupID();
            String groupName = dataSyncGroups.getSyncTableGroupName();

            List<SyncUtilityClass> syncUtilityClassList = getVanAndServerColumns(groupId);
            logger.debug("Fetched SyncUtilityClass for groupId {}: {}", groupId,
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(syncUtilityClassList));

            // Track table-level results for this group
            List<Map<String, Object>> tableDetailsList = new ArrayList<>();
            boolean groupHasFailures = false;
            boolean groupHasCriticalFailure = false; // Track critical failures at group level

            for (SyncUtilityClass obj : syncUtilityClassList) {
                String tableKey = obj.getSchemaName() + "." + obj.getTableName();
                boolean tableHasError = false;

                String[] columns = { obj.getVanColumnName(), obj.getServerColumnName() };
                List<Map<String, Object>> syncData;
                try {
                    if (stopTBLaptop)
                        columns = useRenamedColumns(obj.getTableName(), columns[0], columns[1],
                                dataSyncRepository.getTableColumns(obj.getSchemaName(), obj.getTableName()));

                    // get data from DB to sync to server
                    syncData = getDataToSync(obj.getSchemaName(), obj.getTableName(), columns[0]);
                } catch (Exception e) {
                    if (!stopTBLaptop)
                        throw e;
                    // StopTB camp laptop: one table that cannot be read must not stop the upload of the others;
                    // its rows stay unprocessed and go on the next upload
                    logger.error("Upload of table {} skipped: {}", tableKey, e.getMessage());
                    groupHasFailures = true;
                    Map<String, Object> tableDetails = new HashMap<>();
                    tableDetails.put("tableName", obj.getTableName());
                    tableDetails.put("schemaName", obj.getSchemaName());
                    tableDetails.put("status", "failed");
                    tableDetails.put("totalRecords", 0);
                    tableDetails.put("successfulRecords", 0);
                    tableDetails.put("failedRecords", 0);
                    tableDetails.put("failureReasons", List.of("Table could not be read: " + e.getMessage()));
                    tableDetailsList.add(tableDetails);
                    continue;
                }
                logger.info("Fetched syncData for schema {} and table {}: {}", obj.getSchemaName(), obj.getTableName(),
                        objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(syncData));

                if (syncData != null && syncData.size() > 0) {
                    int dataSize = syncData.size();
                    int startIndex = 0;
                    int fullBatchCount = dataSize / BATCH_SIZE;
                    int remainder = dataSize % BATCH_SIZE;

                    // Track table-level success/failure counts
                    int totalRecords = dataSize;
                    int successfulRecords = 0;
                    int failedRecords = 0;
                    List<String> tableFailureReasons = new ArrayList<>();

                    logger.info("Starting batch sync for schema: {}, table: {} with {} full batches and {} remainder",
                            obj.getSchemaName(), obj.getTableName(), fullBatchCount, remainder);

                    // Process full batches
                    for (int i = 0; i < fullBatchCount && !tableHasError; i++) {
                        List<Map<String, Object>> syncDataBatch = getBatchOfAskedSizeDataToSync(syncData, startIndex,
                                BATCH_SIZE);

                        Map<String, Object> syncResult = syncDataToServer(vanID, obj.getSchemaName(),
                                obj.getTableName(),
                                obj.getVanAutoIncColumnName(), columns[1], syncDataBatch, user,
                                Authorization, token);

                        if (syncResult == null) {
                            logger.error("Sync failed for batch {} in schema: {}, table: {}", i, obj.getSchemaName(),
                                    obj.getTableName());
                            tableHasError = true;
                            failedRecords += syncDataBatch.size();
                            groupHasFailures = true;
                            tableFailureReasons.add("Batch " + i + " sync returned null response");
                            break;
                        }

                        String status = (String) syncResult.get("status");
                        int batchSuccessCount = (Integer) syncResult.get("successCount");
                        int batchFailCount = (Integer) syncResult.get("failCount");
                        @SuppressWarnings("unchecked")
                        List<String> batchFailureReasons = (List<String>) syncResult.get("failureReasons");

                        successfulRecords += batchSuccessCount;
                        failedRecords += batchFailCount;

                        if (batchFailureReasons != null && !batchFailureReasons.isEmpty()) {
                            tableFailureReasons.addAll(batchFailureReasons);
                            groupHasFailures = true;
                        }

                        if (status.equals("Sync failed")) {
                            tableHasError = true;
                            break;
                        }

                        startIndex += BATCH_SIZE;
                    }

                    // Process remainder batch if no error in full batches
                    if (!tableHasError && remainder > 0) {
                        List<Map<String, Object>> syncDataBatch = getBatchOfAskedSizeDataToSync(syncData, startIndex,
                                remainder);

                        Map<String, Object> syncResult = syncDataToServer(vanID, obj.getSchemaName(),
                                obj.getTableName(),
                                obj.getVanAutoIncColumnName(), columns[1], syncDataBatch, user,
                                Authorization, token);

                        if (syncResult == null) {
                            logger.error("Sync failed for remaining data in schema: {}, table: {}", obj.getSchemaName(),
                                    obj.getTableName());
                            failedRecords += syncDataBatch.size();
                            groupHasFailures = true;
                            tableFailureReasons.add("Remainder batch sync returned null response");
                        } else {
                            String status = (String) syncResult.get("status");
                            int batchSuccessCount = (Integer) syncResult.get("successCount");
                            int batchFailCount = (Integer) syncResult.get("failCount");
                            @SuppressWarnings("unchecked")
                            List<String> batchFailureReasons = (List<String>) syncResult.get("failureReasons");

                            successfulRecords += batchSuccessCount;
                            failedRecords += batchFailCount;

                            if (batchFailureReasons != null && !batchFailureReasons.isEmpty()) {
                                tableFailureReasons.addAll(batchFailureReasons);
                                groupHasFailures = true;
                            }

                            if (status.equals("Sync failed")) {
                                groupHasFailures = true;
                            }
                        }
                    }

                    // Determine table status
                    String tableStatus;
                    if (successfulRecords == totalRecords && failedRecords == 0) {
                        tableStatus = "success";
                    } else if (failedRecords == totalRecords && successfulRecords == 0) {
                        tableStatus = "failed";
                        // groupHasCriticalFailure = true; // Mark as critical failure
                        groupHasFailures = true;
                    } else if (successfulRecords > 0 && failedRecords > 0) {
                        tableStatus = "partial";
                        groupHasFailures = true;
                    } else {
                        tableStatus = "failed";
                        // groupHasCriticalFailure = true;
                        groupHasFailures = true;
                    }

                    // Create detailed table info with failure reasons
                    Map<String, Object> tableDetails = new HashMap<>();
                    tableDetails.put("tableName", obj.getTableName());
                    tableDetails.put("schemaName", obj.getSchemaName());
                    tableDetails.put("status", tableStatus);
                    tableDetails.put("totalRecords", totalRecords);
                    tableDetails.put("successfulRecords", successfulRecords);
                    tableDetails.put("failedRecords", failedRecords);

                    // Add failure reasons only if there are any failures
                    if (!tableFailureReasons.isEmpty()) {
                        tableDetails.put("failureReasons", tableFailureReasons);
                    }

                    tableDetailsList.add(tableDetails);

                    logger.info("Table sync summary - {}: {} (Success: {}, Failed: {}, Total: {}, Failure Reasons: {})",
                            tableKey, tableStatus, successfulRecords, failedRecords, totalRecords,
                            tableFailureReasons.isEmpty() ? "None" : tableFailureReasons);

                } else {
                    logger.info("No data to sync for schema {} and table {}", obj.getSchemaName(), obj.getTableName());

                    Map<String, Object> tableDetails = new HashMap<>();
                    tableDetails.put("tableName", obj.getTableName());
                    tableDetails.put("schemaName", obj.getSchemaName());
                    tableDetails.put("status", "no_data");
                    tableDetails.put("totalRecords", 0);
                    tableDetails.put("successfulRecords", 0);
                    tableDetails.put("failedRecords", 0);
                    tableDetailsList.add(tableDetails);
                }

                // Continue processing all tables in the group - NO BREAK HERE
            }

            // Determine overall group status based on table results
            // String groupStatus;
            // long successTables = tableDetailsList.stream()
            // .filter(table -> "success".equals(table.get("status")) ||
            // "no_data".equals(table.get("status")))
            // .count();
            // long partialTables = tableDetailsList.stream()
            // .filter(table -> "partial".equals(table.get("status")))
            // .count();
            // long failedTables = tableDetailsList.stream()
            // .filter(table -> "failed".equals(table.get("status")))
            // .count();

            // if (groupHasCriticalFailure) {
            // // If group has critical failure (100% failed tables), mark as failed
            // groupStatus = "failed";
            // } else if (failedTables == 0 && partialTables == 0) {
            // // All tables succeeded or had no data
            // groupStatus = "completed";
            // } else if (failedTables > 0 && successTables == 0 && partialTables == 0) {
            // // All tables failed
            // groupStatus = "failed";
            // } else {
            // // Mixed results - some success, some partial, some failed
            // groupStatus = "partial";
            // }

            // Determine overall group status based on table results
            String groupStatus;
            long successTables = tableDetailsList.stream()
                    .filter(table -> "success".equals(table.get("status")) || "no_data".equals(table.get("status")))
                    .count();
            long partialTables = tableDetailsList.stream()
                    .filter(table -> "partial".equals(table.get("status")))
                    .count();
            long failedTables = tableDetailsList.stream()
                    .filter(table -> "failed".equals(table.get("status")))
                    .count();

            if (failedTables == 0 && partialTables == 0) {
                // All tables succeeded or had no data
                groupStatus = "completed";
            } else if (failedTables == tableDetailsList.size()) {
                // ALL tables failed (100% failure at group level)
                groupStatus = "failed";
            } else if (successTables > 0 && (failedTables > 0 || partialTables > 0)) {
                // Mixed results - some success with some failures/partials
                groupStatus = "partial";
            } else if (partialTables > 0 && failedTables == 0) {
                // Only partial and success tables (no complete failures)
                groupStatus = "partial";
            } else {
                // All other mixed scenarios
                groupStatus = "partial";
            }
            // Create group response
            Map<String, Object> groupResponse = new HashMap<>();
            groupResponse.put("syncTableGroupID", groupId);
            groupResponse.put("syncTableGroupName", groupName != null ? groupName : "Group " + groupId);
            groupResponse.put("status", groupStatus);
            groupResponse.put("tables", tableDetailsList);
            groupResponse.put("summary", Map.of(
                    "totalTables", tableDetailsList.size(),
                    "successfulTables", successTables,
                    "partialTables", partialTables,
                    "failedTables", failedTables));

            responseStatus.add(groupResponse);

            // Continue to next group - NO BREAK HERE, process ALL groups
        }

        // Create final response
        Map<String, Object> finalResponse = new HashMap<>();

        // Check if any group failed completely
        boolean anyGroupFailed = responseStatus.stream()
                .anyMatch(group -> "failed".equals(((Map<String, Object>) group).get("status")));

        // Check if there was any data to sync
        boolean hasData = responseStatus.stream()
                .anyMatch(group -> {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> tables = (List<Map<String, Object>>) ((Map<String, Object>) group)
                            .get("tables");
                    return tables.stream().anyMatch(table -> !("no_data".equals(table.get("status"))));
                });

        if (!hasData) {
            return "No data to sync";
        } else if (anyGroupFailed) {
            finalResponse.put("response", "Data sync completed with failures");
            finalResponse.put("groupsProgress", responseStatus);
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(finalResponse);
        } else {
            finalResponse.put("response", "Data sync completed successfully");
            finalResponse.put("groupsProgress", responseStatus);
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(finalResponse);
        }
    }

    private List<SyncUtilityClass> getVanAndServerColumns(Integer groupID) throws Exception {
        List<SyncUtilityClass> syncUtilityClassList = getVanAndServerColumnList(groupID);
        if (stopTBLaptop)
            syncUtilityClassList = skipTablesUploadedByLaterGroup(syncUtilityClassList, groupID,
                    syncutilityClassRepo.findByDeletedOrderBySyncTableDetailID(false));
        logger.debug("Fetched SyncUtilityClass list for groupID {}: {}", groupID, syncUtilityClassList);
        return syncUtilityClassList;
    }

    /**
     * Inventory tables are configured twice: group 5 (old lists without the store columns of stock-outs and patient
     * issues, batch insert fails) and group 9 "Inventory" (complete). Group 5 ran first and marked the rows uploaded,
     * so central got stock-outs without their camp store. A table that a later group also uploads is skipped here.
     */
    static List<SyncUtilityClass> skipTablesUploadedByLaterGroup(List<SyncUtilityClass> groupTables, int groupID,
            List<SyncUtilityClass> allTables) {
        Map<String, Integer> lastGroup = new HashMap<>();
        for (SyncUtilityClass t : allTables) {
            if (t.getTableName() != null && t.getSyncTableGroupID() != null)
                lastGroup.merge(t.getTableName().toLowerCase(), t.getSyncTableGroupID(), Math::max);
        }
        List<SyncUtilityClass> kept = new ArrayList<>();
        for (SyncUtilityClass t : groupTables) {
            Integer last = t.getTableName() == null ? null : lastGroup.get(t.getTableName().toLowerCase());
            if (last == null || last <= groupID)
                kept.add(t);
        }
        return kept;
    }

    // columns renamed by DB scripts after the sync table lists were written (tb_diagnostic_order: V114 renamed
    // reason_for_refusal to reason_to_close, V117 reverted it, V125 renamed it again)
    private static final Map<String, Map<String, String>> RENAMED_COLUMNS = Map.of("tb_diagnostic_order",
            Map.of("reason_for_refusal", "reason_to_close", "reason_to_close", "reason_for_refusal"));

    /**
     * The sync table list may still name a column by its old name (laptop m_synctabledetail has reason_for_refusal,
     * the table has reason_to_close) and the whole upload stopped with "bad SQL grammar". The name the table really
     * has is used in both the van and the server column lists (central has the same DB version).
     */
    static String[] useRenamedColumns(String tableName, String vanColumns, String serverColumns,
            Set<String> tableColumns) {
        Map<String, String> renamed = tableName == null ? null : RENAMED_COLUMNS.get(tableName.toLowerCase());
        if (renamed == null || tableColumns == null || tableColumns.isEmpty())
            return new String[] { vanColumns, serverColumns };
        for (Map.Entry<String, String> r : renamed.entrySet()) {
            if (!tableColumns.contains(r.getKey()) && tableColumns.contains(r.getValue())) {
                String listed = "(?i)\\b" + r.getKey() + "\\b";
                vanColumns = vanColumns == null ? null : vanColumns.replaceAll(listed, r.getValue());
                serverColumns = serverColumns == null ? null : serverColumns.replaceAll(listed, r.getValue());
            }
        }
        return new String[] { vanColumns, serverColumns };
    }

    public List<SyncUtilityClass> getVanAndServerColumnList(Integer groupID) throws Exception {
        List<SyncUtilityClass> syncUtilityClassList = syncutilityClassRepo
                .findBySyncTableGroupIDAndDeletedOrderBySyncTableDetailID(groupID, false);
        logger.debug("Fetched SyncUtilityClass list from repository for groupID {}: {}", groupID, syncUtilityClassList);
        return syncUtilityClassList;
    }

    private List<Map<String, Object>> getDataToSync(String schemaName, String tableName, String columnNames)
            throws Exception {
        logger.info("Fetching data to sync for schema: {}, table: {}, columns: {}", schemaName, tableName, columnNames);
        List<Map<String, Object>> resultSetList = dataSyncRepository.getDataForGivenSchemaAndTable(schemaName,
                tableName, columnNames);
        if (resultSetList != null) {
            logger.debug("Fetched {} records for schema '{}', table '{}'", resultSetList.size(), schemaName, tableName);
            if (!resultSetList.isEmpty()) {
                logger.debug("Sample record: {}", resultSetList.get(0));
            }
        } else {
            logger.debug("No records found for schema '{}', table '{}'", schemaName, tableName);
        }
        return resultSetList;
    }

    private List<Map<String, Object>> getBatchOfAskedSizeDataToSync(List<Map<String, Object>> syncData, int startIndex,
            int size) throws Exception {
        List<Map<String, Object>> syncDataOfBatchSize = syncData.subList(startIndex, (startIndex + size));
        return syncDataOfBatchSize;
    }

    public Map<String, Object> syncDataToServer(int vanID, String schemaName, String tableName,
            String vanAutoIncColumnName, String serverColumns, List<Map<String, Object>> dataToBesync,
            String user, String Authorization, String token) throws Exception {

        RestTemplate restTemplate = new RestTemplate();

        // Configure timeouts
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(60000); // 60 seconds to connect
        factory.setReadTimeout(600000); // 10 minutes to read response
        restTemplate.setRequestFactory(factory);

        Integer facilityID = masterVanRepo.getFacilityID(vanID);

        GsonBuilder gsonBuilder = new GsonBuilder();
        gsonBuilder.serializeNulls();
        Gson gson = gsonBuilder.create();

        Map<String, Object> dataMap = new HashMap<>();
        dataMap.put("schemaName", schemaName);
        dataMap.put("tableName", tableName);
        dataMap.put("vanAutoIncColumnName", vanAutoIncColumnName);
        dataMap.put("serverColumns", serverColumns);
        dataMap.put("syncData", dataToBesync);
        dataMap.put("syncedBy", user);
        if (facilityID != null)
            dataMap.put("facilityID", facilityID);

        String requestOBJ = gson.toJson(dataMap);
        HttpEntity<Object> request = RestTemplateUtil.createRequestEntity(requestOBJ, Authorization, "datasync");

        logger.info("Syncing {} records for table {}", dataToBesync.size(), tableName);

        int successCount = 0;
        int failCount = 0;
        List<String> successVanSerialNos = new ArrayList<>();
        List<String> failedVanSerialNos = new ArrayList<>();
        List<String> failureReasons = new ArrayList<>();

        try {
            ResponseEntity<String> response = restTemplate.exchange(dataSyncUploadUrl, HttpMethod.POST,
                    request, String.class);

            logger.info("Response from server: status={}, hasBody={}, getBody={}",
                    response.getStatusCode(), response.hasBody(), response.getBody());

            if (response != null && response.hasBody()) {
                try {
                    JSONObject obj = new JSONObject(response.getBody());

                    int statusCode = obj.optInt("statusCode", 200);
                    String errorMessage = obj.optString("errorMessage", "");

                    // Check for ACTUAL errors - status >= 400 OR errorMessage is not "Success"
                    if (statusCode >= 400 || (!errorMessage.isEmpty() && !errorMessage.equalsIgnoreCase("Success"))) {
                        logger.error("Server returned error: {}", errorMessage);

                        // Mark all as failed
                        for (Map<String, Object> map : dataToBesync) {
                            failedVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                            failureReasons.add(errorMessage);
                        }
                        failCount = failedVanSerialNos.size();

                    } else if (obj.has("data")) {
                        JSONObject dataObj = obj.getJSONObject("data");

                        if (dataObj.has("records")) {
                            JSONArray recordsArr = dataObj.getJSONArray("records");
                            for (int i = 0; i < recordsArr.length(); i++) {
                                JSONObject record = recordsArr.getJSONObject(i);
                                String vanSerialNo = record.getString("vanSerialNo");
                                boolean success = record.getBoolean("success");

                                if (success) {
                                    successVanSerialNos.add(vanSerialNo);
                                    successCount++;
                                } else {
                                    failedVanSerialNos.add(vanSerialNo);
                                    failCount++;
                                    String reason = record.optString("reason", "Unknown error");
                                    failureReasons.add(reason);
                                }
                            }
                        } else if (tableName.equalsIgnoreCase("m_beneficiaryregidmapping")) {
                            String respMsg = dataObj.optString("response", "");

                            if (respMsg.toLowerCase().contains("success") && statusCode == 200) {
                                for (Map<String, Object> map : dataToBesync) {
                                    successVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                                }
                                successCount = successVanSerialNos.size();
                            } else {
                                for (Map<String, Object> map : dataToBesync) {
                                    failedVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                                    failureReasons.add(respMsg.isEmpty() ? "Sync failed" : respMsg);
                                }
                                failCount = failedVanSerialNos.size();
                            }
                        }
                    }
                } catch (JSONException e) {
                    logger.error("Failed to parse server response: {}", e.getMessage(), e);
                    for (Map<String, Object> map : dataToBesync) {
                        failedVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                        failureReasons.add("Invalid server response");
                    }
                    failCount = failedVanSerialNos.size();
                }
            } else {
                logger.error("Empty response from server");
                for (Map<String, Object> map : dataToBesync) {
                    failedVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                    failureReasons.add("Empty server response");
                }
                failCount = failedVanSerialNos.size();
            }

        } catch (ResourceAccessException e) {
            logger.error("Connection error during sync: {}", e.getMessage(), e);

            // Mark all as failed due to connection error
            String reason = SyncFailureReason.forConnectionError(e);
            for (Map<String, Object> map : dataToBesync) {
                failedVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                failureReasons.add(reason);
            }
            failCount = failedVanSerialNos.size();

        } catch (RestClientResponseException e) {
            logger.error("Central returned HTTP {} during sync of {}: {}", e.getStatusCode().value(), tableName,
                    e.getResponseBodyAsString(), e);

            String reason = SyncFailureReason.forHttpError(e);
            for (Map<String, Object> map : dataToBesync) {
                failedVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                failureReasons.add(reason);
            }
            failCount = failedVanSerialNos.size();

        } catch (Exception e) {
            logger.error("Unexpected error during sync: {}", e.getMessage(), e);

            String reason = SyncFailureReason.forOtherError(e);
            for (Map<String, Object> map : dataToBesync) {
                failedVanSerialNos.add(String.valueOf(map.get(vanAutoIncColumnName)));
                failureReasons.add(reason);
            }
            failCount = failedVanSerialNos.size();
        }

        logger.info("Sync complete - Success: {}, Failed: {}", successCount, failCount);

        // Update processed flags
        if (!successVanSerialNos.isEmpty()) {
            dataSyncRepository.updateProcessedFlagInVan(schemaName, tableName, successVanSerialNos,
                    vanAutoIncColumnName, user, "P", "null");
        }
        if (!failedVanSerialNos.isEmpty()) {
            String firstError = failureReasons.isEmpty() ? "Unknown error" : failureReasons.get(0);
            logger.warn("Upload failed for {} {} row(s) {}: {}", tableName, failedVanSerialNos.size(),
                    failedVanSerialNos, firstError);
            dataSyncRepository.updateProcessedFlagInVan(schemaName, tableName, failedVanSerialNos,
                    vanAutoIncColumnName, user, "F", firstError);
        }

        Map<String, Object> result = new HashMap<>();
        if (successCount > 0 && failCount == 0) {
            result.put("status", "Data successfully synced");
        } else if (successCount > 0 && failCount > 0) {
            result.put("status", "Partial success");
        } else {
            result.put("status", "Sync failed");
        }

        result.put("successCount", successCount);
        result.put("failCount", failCount);

        return result;
    }

    public StringBuilder getVanSerialNoListForSyncedData(String vanAutoIncColumnName,
            List<Map<String, Object>> dataToBesync) throws Exception {
        // comma separated van serial no
        StringBuilder vanSerialNos = new StringBuilder();

        int pointer1 = 0;
        for (Map<String, Object> map : dataToBesync) {
            if (pointer1 == dataToBesync.size() - 1)
                vanSerialNos.append(map.get(vanAutoIncColumnName.trim()));
            else
                vanSerialNos.append(map.get(vanAutoIncColumnName.trim()) + ",");

            pointer1++;
        }
        return vanSerialNos;
    }

    public String getDataSyncGroupDetails() {
        List<DataSyncGroups> dataSyncGroupList = dataSyncGroupsRepo.findByDeleted(false);
        if (dataSyncGroupList != null)
            return new Gson().toJson(dataSyncGroupList);
        else
            return null;
    }
}