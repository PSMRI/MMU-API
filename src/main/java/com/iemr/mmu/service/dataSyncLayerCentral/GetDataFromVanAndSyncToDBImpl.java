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
package com.iemr.mmu.service.dataSyncLayerCentral;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncUploadDataDigester;
import com.iemr.mmu.service.dataSyncActivity.SyncResult;

@Service
public class GetDataFromVanAndSyncToDBImpl implements GetDataFromVanAndSyncToDB {

    private static final String SERVER_COLUMNS_NOT_REQUIRED = null; // Renamed for clarity
    private static final Logger logger = LoggerFactory.getLogger(GetDataFromVanAndSyncToDBImpl.class);

    @Autowired
    private DataSyncRepositoryCentral dataSyncRepositoryCentral;

    @Autowired
    private GetDownSyncDataFromCentral getDownSyncDataFromCentral;

    @Value("${downSync.markDeliveredOnUpSync:true}")
    private boolean markDownSyncedOnUpSync;

    // fill VanSerialNo / SyncFacilityID from the van row when not sent by name (see fillVanKeys)
    @Value("${dataSync.fillVanKeys:true}")
    private boolean fillVanKeysEnabled = true;

    // replace van IDs in link columns by central IDs (see translateVanLinks); off by default, on for StopTB central
    @Value("${dataSync.translateVanLinks:false}")
    private boolean translateVanLinksEnabled;

    // a row central 3.8.x / 3.9.x saved without VanSerialNo is found by VanID + VisitCode + beneficiary and given the
    // van's ID (see DataSyncRepositoryCentral.claimEmptyLabelRow); works only together with translateVanLinks
    @Value("${dataSync.claimEmptyVanLabels:true}")
    private boolean claimEmptyLabelsEnabled = true;

    @Autowired
    private VanKeyFallback vanKeyFallback;

    // link column -> {table it points to, that table's ID column}
    private static final Map<String, String[]> VAN_LINKS = new LinkedHashMap<>();
    static {
        VAN_LINKS.put("BenVisitID", new String[] { "t_benvisitdetail", "BenVisitID" });
        VAN_LINKS.put("PrescriptionID", new String[] { "t_prescription", "PrescriptionID" });
        // Stop TB tables (tb_stoptb_general_examination, tb_stoptb_general_opd) name the visit link benVisitID
        VAN_LINKS.put("benVisitID", new String[] { "t_benvisitdetail", "BenVisitID" });
    }

    // tables whose old uploads may lack VanSerialNo, with their ID column (claimEmptyLabelRow)
    private static final Map<String, String> EMPTY_LABEL_TABLES = Map.of("t_benvisitdetail", "BenVisitID",
            "t_prescription", "PrescriptionID");

    private static final Map<Integer, List<String>> TABLE_GROUPS = new HashMap<>();
    static {
        TABLE_GROUPS.put(1,
                Arrays.asList("m_beneficiaryregidmapping", "i_beneficiaryaccount", "i_beneficiaryaddress",
                        "i_beneficiarycontacts", "i_beneficiarydetails", "i_beneficiaryfamilymapping",
                        "i_beneficiaryidentity", "i_beneficiarymapping"));

        TABLE_GROUPS.put(2,
                Arrays.asList("t_benvisitdetail", "t_phy_anthropometry", "t_phy_vitals", "t_benadherence", "t_anccare",
                        "t_pnccare", "t_ncdscreening", "t_ncdcare", "i_ben_flow_outreach", "t_covid19", "t_idrsdetails",
                        "t_physicalactivity"));

        TABLE_GROUPS.put(3,
                Arrays.asList("t_phy_generalexam", "t_phy_headtotoe", "t_sys_obstetric", "t_sys_gastrointestinal",
                        "t_sys_cardiovascular", "t_sys_respiratory", "t_sys_centralnervous",
                        "t_sys_musculoskeletalsystem", "t_sys_genitourinarysystem"));

        TABLE_GROUPS.put(4,
                Arrays.asList("t_ancdiagnosis", "t_ncddiagnosis", "t_pncdiagnosis", "t_benchiefcomplaint",
                        "t_benclinicalobservation", "t_prescription", "t_prescribeddrug", "t_lab_testorder",
                        "t_benreferdetails"));

        TABLE_GROUPS.put(5, Arrays.asList("t_lab_testresult", "t_physicalstockentry", "t_patientissue",
                "t_facilityconsumption", "t_itemstockentry", "t_itemstockexit"));

        TABLE_GROUPS.put(6, Arrays.asList("t_benmedhistory", "t_femaleobstetrichistory", "t_benmenstrualdetails",
                "t_benpersonalhabit", "t_childvaccinedetail1", "t_childvaccinedetail2", "t_childoptionalvaccinedetail",
                "t_ancwomenvaccinedetail", "t_childfeedinghistory", "t_benallergyhistory", "t_bencomorbiditycondition",
                "t_benmedicationhistory", "t_benfamilyhistory", "t_perinatalhistory", "t_developmenthistory"));

        TABLE_GROUPS.put(7,
                Arrays.asList("t_cancerfamilyhistory", "t_cancerpersonalhistory", "t_cancerdiethistory",
                        "t_cancerobstetrichistory", "t_cancervitals", "t_cancersignandsymptoms", "t_cancerlymphnode",
                        "t_canceroralexamination", "t_cancerbreastexamination", "t_cancerabdominalexamination",
                        "t_cancergynecologicalexamination", "t_cancerdiagnosis", "t_cancerimageannotation"));

        TABLE_GROUPS.put(8, Arrays.asList("i_beneficiaryimage"));

        TABLE_GROUPS.put(9,
                Arrays.asList("t_itemstockentry", "t_itemstockexit", "t_patientissue", "t_physicalstockentry",
                        "t_stockadjustment", "t_stocktransfer", "t_patientreturn", "t_facilityconsumption", "t_indent",
                        "t_indentissue", "t_indentorder", "t_saitemmapping"));

    }

    public String syncDataToServer(String requestOBJ, String Authorization) throws Exception {

        ObjectMapper mapper = new ObjectMapper();
        SyncUploadDataDigester syncUploadDataDigester = mapper.readValue(requestOBJ, SyncUploadDataDigester.class);
        List<Map<String, Object>> dataToBesync = syncUploadDataDigester.getSyncData();
        List<SyncResult> syncResults = new ArrayList<>(); // <-- define here

        if (syncUploadDataDigester == null || syncUploadDataDigester.getTableName() == null) {
            logger.error("Invalid SyncUploadDataDigester object or tableName is null.");
            return "Error: Invalid sync request.";
        }

        String syncTableName = syncUploadDataDigester.getTableName();
        // Handle specific tables first, if their logic is distinct
        if ("m_beneficiaryregidmapping".equalsIgnoreCase(syncTableName)) {
            String result = update_M_BeneficiaryRegIdMapping_for_provisioned_benID(syncUploadDataDigester, syncResults);
            if ("data sync passed".equals(result)) {
                return "Sync successful for m_beneficiaryregidmapping.";
            } else {
                logger.error("Sync failed for m_beneficiaryregidmapping: {}", result);
                return "Sync failed for m_beneficiaryregidmapping.";
            }
        } else {
            boolean syncSuccess = true;
            String errorMessage = "";
            if (syncTableName != null && !syncTableName.isEmpty()) {
                boolean foundInGroup = false;

                for (Map<String, Object> map : dataToBesync) {
                    if (map.get("tableName") != null
                            && map.get("tableName").toString().equalsIgnoreCase(syncTableName)) {
                        syncSuccess = syncTablesInGroup(syncUploadDataDigester.getSchemaName(), syncTableName,
                                syncUploadDataDigester, syncResults);
                        foundInGroup = true;
                        break;
                    }
                }
                if (!foundInGroup) {
                    logger.warn("Table '{}' not found in any predefined groups. Proceeding with generic sync logic.",
                            syncTableName);
                    syncSuccess = performGenericTableSync(syncUploadDataDigester, syncResults);
                }
            } else {

                for (Map.Entry<Integer, List<String>> entry : TABLE_GROUPS.entrySet()) {
                    Integer groupId = entry.getKey();
                    List<String> tablesInGroup = entry.getValue();
                    for (String table : tablesInGroup) {
                        try {

                            boolean currentTableSyncResult = syncTablesInGroup(syncUploadDataDigester.getSchemaName(),
                                    table, syncUploadDataDigester, syncResults);
                            if (!currentTableSyncResult) {
                                syncSuccess = false;
                                errorMessage += "Failed to sync table: " + table + " in Group " + groupId + ". ";
                                logger.error("Sync failed for table '{}' in Group {}. Error: {}", table, groupId,
                                        errorMessage);

                            } else {
                                logger.info("Successfully synced table: {} in Group {}", table, groupId);
                            }
                        } catch (Exception e) {
                            syncSuccess = false;
                            errorMessage += "Exception during sync for table: " + table + " in Group " + groupId + ": "
                                    + e.getMessage() + ". ";
                            logger.error("Exception during sync for table '{}' in Group {}: {}", table, groupId,
                                    e.getMessage(), e);
                        }
                    }
                }
            }

            Map<String, Object> responseMap = new HashMap<>();
            responseMap.put("statusCode", 200);
            responseMap.put("message", "Data sync completed");
            responseMap.put("records", syncResults);
            logger.info("Response = " + responseMap);
            logger.info("Sync Results = " + syncResults);
            return new ObjectMapper().writeValueAsString(responseMap);

        }
    }

    private boolean syncTablesInGroup(String schemaName, String currentTableName,
            SyncUploadDataDigester originalDigester, List<SyncResult> syncResults) {

        // Filter syncData for this specific table
        List<Map<String, Object>> filteredData = new ArrayList<>();
        for (Map<String, Object> map : originalDigester.getSyncData()) {
            if (map.get("tableName") != null &&
                    map.get("tableName").toString().equalsIgnoreCase(currentTableName)) {
                filteredData.add(map);
            }
        }

        logger.info("Filtered {} records for table {}", filteredData.size(), currentTableName);

        if (filteredData.isEmpty()) {
            logger.info("No data found for table: {}", currentTableName);
            return true; // No data to sync is considered success
        }

        SyncUploadDataDigester tableSpecificDigester = new SyncUploadDataDigester();
        tableSpecificDigester.setSchemaName(schemaName);
        tableSpecificDigester.setTableName(currentTableName);
        tableSpecificDigester.setSyncedBy(originalDigester.getSyncedBy());
        tableSpecificDigester.setFacilityID(originalDigester.getFacilityID());
        tableSpecificDigester.setVanAutoIncColumnName(originalDigester.getVanAutoIncColumnName());
        tableSpecificDigester.setServerColumns(originalDigester.getServerColumns());
        tableSpecificDigester.setSyncData(filteredData); // Use filtered data

        return performGenericTableSync(tableSpecificDigester, syncResults);
    }

    private String update_M_BeneficiaryRegIdMapping_for_provisioned_benID(
            SyncUploadDataDigester syncUploadDataDigester, List<SyncResult> syncResults) {

        List<Map<String, Object>> dataToBesync = syncUploadDataDigester.getSyncData();
        List<Object[]> syncData = new ArrayList<>();

        String query = getqueryFor_M_BeneficiaryRegIdMapping(syncUploadDataDigester.getSchemaName(),
                syncUploadDataDigester.getTableName());

        for (Map<String, Object> map : dataToBesync) {
            if (map.get("BenRegId") != null && map.get("BeneficiaryID") != null && map.get("VanID") != null) {
                Object[] objArr = new Object[4];
                objArr[0] = syncUploadDataDigester.getSyncedBy(); // SyncedBy
                objArr[1] = String.valueOf(map.get("BenRegId"));
                objArr[2] = String.valueOf(map.get("BeneficiaryID"));
                objArr[3] = String.valueOf(map.get("VanID"));
                syncData.add(objArr);
            } else {
                logger.warn(
                        "Skipping record in m_beneficiaryregidmapping due to missing BenRegId, BeneficiaryID, or VanID: {}",
                        map);
            }
        }

        if (!syncData.isEmpty()) {
            try {
                int[] i = dataSyncRepositoryCentral.syncDataToCentralDB(syncUploadDataDigester.getSchemaName(),
                        syncUploadDataDigester.getTableName(), syncUploadDataDigester.getServerColumns(), query,
                        syncData);

                if (i.length == syncData.size()) {
                    logger.info("Successfully updated {} records for m_beneficiaryregidmapping.", i.length);
                    return "data sync passed";
                } else {
                    logger.error(
                            "Partial update for m_beneficiaryregidmapping. Expected {} updates, got {}. Failed records: {}",
                            syncData.size(), i.length, getFailedRecords(i, syncData));
                    return "Partial data sync for m_beneficiaryregidmapping.";
                }
            } catch (Exception e) {
                logger.error("Exception during update for m_beneficiaryregidmapping: {}", e.getMessage(), e);
                return "Error during sync for m_beneficiaryregidmapping: " + e.getMessage();
            }
        } else {
            logger.info("No data to sync for m_beneficiaryregidmapping.");
            return "data sync passed";
        }
    }

    private String getqueryFor_M_BeneficiaryRegIdMapping(String schemaName, String tableName) {
        StringBuilder queryBuilder = new StringBuilder(" UPDATE ");
        queryBuilder.append(schemaName).append(".").append(tableName);
        queryBuilder.append(" SET ");
        queryBuilder.append("Provisioned = true, SyncedDate = now(), syncedBy = ?");
        queryBuilder.append(" WHERE ");
        queryBuilder.append(" BenRegId = ? ");
        queryBuilder.append(" AND ");
        queryBuilder.append(" BeneficiaryID = ? ");
        queryBuilder.append(" AND ");
        queryBuilder.append(" VanID = ? ");

        return queryBuilder.toString();
    }

    public String update_I_BeneficiaryDetails_for_processed_in_batches(SyncUploadDataDigester syncUploadDataDigester) {
        List<Object[]> syncData = new ArrayList<>();

        String query = getQueryFor_I_BeneficiaryDetails(syncUploadDataDigester.getSchemaName(),
                syncUploadDataDigester.getTableName());

        int limit = 1000;
        int offset = 0;
        int totalProcessed = 0;

        String problematicWhereClause = " WHERE Processed <> 'P' AND VanID IS NOT NULL "; // Define it explicitly

        while (true) {
            List<Map<String, Object>> batch;
            try {

                batch = dataSyncRepositoryCentral.getBatchForBenDetails(
                        syncUploadDataDigester,
                        problematicWhereClause,
                        limit,
                        offset);
            } catch (Exception e) {
                logger.error("Error fetching batch for i_beneficiarydetails: {}", e.getMessage(), e);
                return "Error fetching data for i_beneficiarydetails: " + e.getMessage();
            }

            if (totalProcessed > 0 || syncData.isEmpty()) { // syncData.isEmpty() means no records to process, still a
                                                            // "success"
                logger.info("Finished processing i_beneficiarydetails. Total records processed: {}", totalProcessed);
                return "data sync passed";
            } else {
                logger.error("No records were processed for i_beneficiarydetails or an unknown error occurred.");
                return "No data processed or sync failed for i_beneficiarydetails.";
            }
        }
    }

    private String getQueryFor_I_BeneficiaryDetails(String schemaName, String tableName) {
        StringBuilder queryBuilder = new StringBuilder(" UPDATE ");
        queryBuilder.append(schemaName).append(".").append(tableName);
        queryBuilder.append(" SET ");
        queryBuilder.append("Processed = 'P', SyncedDate = now(), SyncedBy = ? ");
        queryBuilder.append(" WHERE ");
        queryBuilder.append("BeneficiaryDetailsId = ? ");
        queryBuilder.append(" AND ");
        queryBuilder.append("VanID = ? ");
        return queryBuilder.toString();
    }

private boolean performGenericTableSync(SyncUploadDataDigester syncUploadDataDigester,
        List<SyncResult> syncResults) {
    List<Map<String, Object>> dataToBesync = syncUploadDataDigester.getSyncData();
    List<Object[]> syncDataListInsert = new ArrayList<>();
    List<Object[]> syncDataListUpdate = new ArrayList<>();
    // same order as syncDataListInsert: what is needed to save a row one by one when the batch insert hits a duplicate
    List<PendingInsert> pendingInserts = new ArrayList<>();

    Map<Integer, Integer> insertIndexMap = new HashMap<>();
    Map<Integer, Integer> updateIndexMap = new HashMap<>();
    Map<Integer, String> vanIDByResultIndex = new HashMap<>();

    boolean overallSuccess = true;

    if (dataToBesync == null || dataToBesync.isEmpty()) {
        logger.info("No data to sync for table: {}", syncUploadDataDigester.getTableName());
        return true;
    }

    String syncTableName = syncUploadDataDigester.getTableName();
    String vanAutoIncColumnName = syncUploadDataDigester.getVanAutoIncColumnName();
    String schemaName = syncUploadDataDigester.getSchemaName();
    Integer facilityIDFromDigester = syncUploadDataDigester.getFacilityID();
    String serverColumns = withCentralSyncColumns(schemaName, syncTableName,
            syncUploadDataDigester.getServerColumns());
    logger.info("Facility ID from digester="+facilityIDFromDigester);
    int vanSerialIndex = Arrays.asList(serverColumns.split(",")).indexOf(vanAutoIncColumnName);
    List<String> serverColumnsList = Arrays.asList(serverColumns.split(","));

    for (Map<String, Object> map : dataToBesync) {
        Map<String, Object> cleanRecord = new HashMap<>();
        
        for (String key : map.keySet()) {
            String cleanKey = key;
            Object value = map.get(key);
            
            // Handle date_format fields
            if (key.startsWith("date_format(") && key.endsWith(")")) {
                int start = key.indexOf("(") + 1;
                int end = key.indexOf(",");
                if (end > start) {
                    cleanKey = key.substring(start, end).trim();
                } else {
                    cleanKey = key.substring(start, key.indexOf(")")).trim();
                }
            }
            
            // CRITICAL FIX: Keep null as null, don't convert to string
            cleanRecord.put(cleanKey.trim(), value);
        }
        if (fillVanKeysEnabled)
            fillVanKeys(cleanRecord, serverColumnsList, vanAutoIncColumnName);
        if (translateVanLinksEnabled) {
            Object linkVanID = cleanRecord.get("VanID") != null ? cleanRecord.get("VanID") : cleanRecord.get("vanID");
            String linkError = translateVanLinks(schemaName, syncTableName, cleanRecord, serverColumnsList,
                    linkVanID == null ? null : String.valueOf(linkVanID));
            if (linkError != null) {
                syncResults.add(new SyncResult(schemaName, syncTableName,
                        String.valueOf(cleanRecord.get(vanAutoIncColumnName)), syncUploadDataDigester.getSyncedBy(),
                        false, linkError));
                overallSuccess = false;
                continue;
            }
        }


        String vanSerialNo = String.valueOf(cleanRecord.get(vanAutoIncColumnName));
        // Column may be "vanID" (Stop TB tables) or "VanID" (standard tables) — check both
        Object vanIDRaw = cleanRecord.get("VanID") != null ? cleanRecord.get("VanID") : cleanRecord.get("vanID");
        String vanID = vanIDRaw != null ? String.valueOf(vanIDRaw) : null;
        int syncFacilityID = 0;

        stampCentralSyncValues(cleanRecord, serverColumnsList, syncUploadDataDigester.getSyncedBy(),
                String.valueOf(LocalDateTime.now()));

        if (facilityIDFromDigester != null) {
            switch (syncTableName.toLowerCase()) {
                case "t_indent":
                case "t_indentorder": {
                    if (cleanRecord.containsKey("FromFacilityID")
                            && cleanRecord.get("FromFacilityID") instanceof Number) {
                        Number fromFacilityID = (Number) cleanRecord.get("FromFacilityID");
                        if (fromFacilityID.intValue() == facilityIDFromDigester) {
                            cleanRecord.put("Processed", "P");
                        }
                    }
                    break;
                }
                case "t_indentissue": {
                    if (cleanRecord.containsKey("ToFacilityID")
                            && cleanRecord.get("ToFacilityID") instanceof Number) {
                        Number toFacilityID = (Number) cleanRecord.get("ToFacilityID");
                        if (toFacilityID.intValue() == facilityIDFromDigester) {
                            cleanRecord.put("Processed", "P");
                        }
                    }
                    break;
                }
                case "t_stocktransfer": {
                    if (cleanRecord.containsKey("TransferToFacilityID")
                            && cleanRecord.get("TransferToFacilityID") instanceof Number) {
                        Number transferToFacilityID = (Number) cleanRecord.get("TransferToFacilityID");
                        if (transferToFacilityID.intValue() == facilityIDFromDigester) {
                            cleanRecord.put("Processed", "P");
                        }
                    }
                    break;
                }
                case "t_itemstockentry": {
                    logger.info("case:t_itemStockEntry"+cleanRecord);
                    if (cleanRecord.containsKey("FacilityID") && cleanRecord.get("FacilityID") instanceof Number) {
                        Number mapFacilityID = (Number) cleanRecord.get("FacilityID");
                       
                        if (mapFacilityID.intValue() == facilityIDFromDigester) {
                            cleanRecord.put("Processed", "P");
                        }
                    }
                    break;
                }
                default:
                    break;
            }
        }

        if (cleanRecord.containsKey("SyncFacilityID") && cleanRecord.get("SyncFacilityID") instanceof Number) {
            syncFacilityID = ((Number) cleanRecord.get("SyncFacilityID")).intValue();
        }

        int recordCheck;
        try {
            recordCheck = dataSyncRepositoryCentral.checkRecordIsAlreadyPresentOrNot(
                    schemaName, syncTableName, vanSerialNo, vanID, vanAutoIncColumnName, syncFacilityID);
            logger.info("Record check result: {}", recordCheck);
        } catch (Exception e) {
            logger.error("Error checking record existence for table {}: VanSerialNo={}, VanID={}. Error: {}",
                    syncTableName, vanSerialNo, vanID, e.getMessage(), e);

            String mainErrorReason = "Record check failed: " + extractMainErrorReason(e);
            syncResults.add(new SyncResult(schemaName, syncTableName, vanSerialNo,
                    syncUploadDataDigester.getSyncedBy(), false, mainErrorReason));
            overallSuccess = false;
            continue;
        }

        // not on central under the van key: an old upload of this visit / prescription may be there without it
        if (recordCheck == 0 && translateVanLinksEnabled && claimEmptyLabelsEnabled
                && EMPTY_LABEL_TABLES.containsKey(syncTableName.toLowerCase())) {
            try {
                DataSyncRepositoryCentral.EmptyLabelClaim claim = dataSyncRepositoryCentral.claimEmptyLabelRow(
                        schemaName, syncTableName, EMPTY_LABEL_TABLES.get(syncTableName.toLowerCase()), vanSerialNo,
                        vanID, cleanRecord.get("VisitCode"), cleanRecord.get("BeneficiaryRegID"),
                        cleanRecord.get("BenVisitID"));
                if (claim != null && claim.centralId() != null)
                    recordCheck = 1; // now carries the van key: the normal update below syncs onto it
                else if (claim != null && claim.reason() != null)
                    logger.warn("{} van ID {} (van {}) inserted as a new row: {}", syncTableName, vanSerialNo, vanID,
                            claim.reason());
            } catch (Exception e) {
                logger.error("Empty-label lookup failed for {} VanSerialNo={} VanID={}: {}", syncTableName,
                        vanSerialNo, vanID, e.getMessage(), e);
                syncResults.add(new SyncResult(schemaName, syncTableName, vanSerialNo,
                        syncUploadDataDigester.getSyncedBy(), false,
                        "Empty-label lookup failed: " + extractMainErrorReason(e)));
                overallSuccess = false;
                continue;
            }
        }

        // not on central under the van key: diagnostic rows may still be there under external_order_id
        VanKeyFallback.Outcome byBusinessKey = null;
        if (recordCheck == 0 && vanKeyFallback != null && vanKeyFallback.handles(syncTableName)) {
            try {
                byBusinessKey = vanKeyFallback.find(schemaName, syncTableName, cleanRecord, vanSerialNo, vanID);
            } catch (Exception e) {
                logger.error("Lookup by business key failed for {} VanSerialNo={} VanID={}: {}", syncTableName,
                        vanSerialNo, vanID, e.getMessage(), e);
                syncResults.add(new SyncResult(schemaName, syncTableName, vanSerialNo,
                        syncUploadDataDigester.getSyncedBy(), false,
                        "Lookup by business key failed: " + extractMainErrorReason(e)));
                overallSuccess = false;
                continue;
            }
            if (byBusinessKey.status() == VanKeyFallback.Status.REFUSED) {
                syncResults.add(new SyncResult(schemaName, syncTableName, vanSerialNo,
                        syncUploadDataDigester.getSyncedBy(), false, "Central row conflict: " + byBusinessKey.reason()));
                overallSuccess = false;
                continue;
            }
        }

        List<Object> currentRecordValues = new ArrayList<>();
        for (String column : serverColumnsList) {
            logger.debug("Column="+column);
            Object value = cleanRecord.get(column.trim());
            // CRITICAL FIX: Don't convert null to string
            if (value == null) {
                currentRecordValues.add(null);
            } else if (value instanceof Boolean) {
                currentRecordValues.add(value);
            } else {
                currentRecordValues.add(String.valueOf(value));
            }
        }

        Object[] objArr = currentRecordValues.toArray();

        if (byBusinessKey != null && byBusinessKey.status() == VanKeyFallback.Status.FOUND) {
            SyncResult result = syncOntoRowFoundByBusinessKey(schemaName, syncTableName, serverColumnsList, objArr,
                    byBusinessKey, vanSerialNo, vanID, syncUploadDataDigester.getSyncedBy());
            if (result.isSuccess() && byBusinessKey.writeKey())
                vanIDByResultIndex.put(syncResults.size(), vanID); // now findable by the van key for down-sync
            syncResults.add(result);
            if (!result.isSuccess())
                overallSuccess = false;
            continue;
        }

        int currentSyncResultIndex = syncResults.size();
        syncResults.add(new SyncResult(schemaName, syncTableName, vanSerialNo,
                syncUploadDataDigester.getSyncedBy(), false, "Pending"));
        vanIDByResultIndex.put(currentSyncResultIndex, vanID);

        Object[] updateParams = buildUpdateParams(objArr, vanSerialNo, syncTableName, cleanRecord, vanID);

        if (recordCheck == 0) {
            insertIndexMap.put(currentSyncResultIndex, syncDataListInsert.size());
            syncDataListInsert.add(objArr);
            pendingInserts.add(new PendingInsert(objArr, updateParams, vanSerialNo, vanID, syncFacilityID));
        } else {
            updateIndexMap.put(currentSyncResultIndex, syncDataListUpdate.size());
            syncDataListUpdate.add(updateParams);
        }
    }

    // FIXED: Initialize as true, set to false only on failures
    boolean insertSuccess = true;
    boolean updateSuccess = true;

    // Process INSERT operations
    if (!syncDataListInsert.isEmpty()) {
        String queryInsert = getQueryToInsertDataToServerDB(schemaName, syncTableName, serverColumns);

        try {
            int[] insertResults = dataSyncRepositoryCentral.syncDataToCentralDB(schemaName, syncTableName,
                    serverColumns, queryInsert, syncDataListInsert);

            for (Map.Entry<Integer, Integer> entry : insertIndexMap.entrySet()) {
                int syncResultIndex = entry.getKey();
                int insertListIndex = entry.getValue();

                boolean success = insertListIndex < insertResults.length && insertResults[insertListIndex] > 0;

                if (!success) {
                    String failedVanSerialNo = getVanSerialNo(syncDataListInsert.get(insertListIndex),
                            vanSerialIndex, syncResults.get(syncResultIndex));
                    String conciseReason = "Insert failed (code: " +
                            (insertListIndex < insertResults.length ? insertResults[insertListIndex] : "unknown") + ")";
                    syncResults.set(syncResultIndex, new SyncResult(schemaName, syncTableName, failedVanSerialNo,
                            syncUploadDataDigester.getSyncedBy(), false, conciseReason));
                    insertSuccess = false;
                    overallSuccess = false;
                } else {
                    syncResults.set(syncResultIndex, new SyncResult(schemaName, syncTableName,
                            syncResults.get(syncResultIndex).getVanSerialNo(),
                            syncUploadDataDigester.getSyncedBy(), true, null));
                }
            }

        } catch (Exception e) {
            String mainErrorReason = extractMainErrorReason(e);
            logger.info("Batch insert failed for table {}: {}", syncTableName, mainErrorReason, e);

            if (isDuplicateKey(e)) {
                // a row of this batch is already on central (the same upload arrived twice, or rows of the
                // failed batch were inserted before the error): save the rows one by one, updating those that
                // are already there instead of storing a second copy
                logger.warn("Duplicate key in batch insert for table {} - saving its {} rows one by one",
                        syncTableName, insertIndexMap.size());
                String queryUpdate = getQueryToUpdateDataToServerDB(schemaName, serverColumns, syncTableName);
                for (Map.Entry<Integer, Integer> entry : insertIndexMap.entrySet()) {
                    SyncResult rowResult = insertOrUpdateRow(schemaName, syncTableName, vanAutoIncColumnName,
                            serverColumns, queryInsert, queryUpdate, pendingInserts.get(entry.getValue()),
                            syncUploadDataDigester.getSyncedBy());
                    syncResults.set(entry.getKey(), rowResult);
                    if (!rowResult.isSuccess()) {
                        insertSuccess = false;
                        overallSuccess = false;
                    }
                }
            } else {
            // Mark ALL inserts as failed
            for (Map.Entry<Integer, Integer> entry : insertIndexMap.entrySet()) {
                int syncResultIndex = entry.getKey();
                int insertListIndex = entry.getValue();
                String vanSerialNo = getVanSerialNo(syncDataListInsert.get(insertListIndex), vanSerialIndex,
                        syncResults.get(syncResultIndex));
                syncResults.set(syncResultIndex, new SyncResult(schemaName, syncTableName, vanSerialNo,
                        syncUploadDataDigester.getSyncedBy(), false, "INSERT: " + mainErrorReason));
            }
            insertSuccess = false;
            overallSuccess = false;
            }
        }
    }

    // Process UPDATE operations
    if (!syncDataListUpdate.isEmpty()) {
        String queryUpdate = getQueryToUpdateDataToServerDB(schemaName, serverColumns, syncTableName);

        try {
            int[] updateResults = dataSyncRepositoryCentral.syncDataToCentralDB(schemaName, syncTableName,
                    serverColumns, queryUpdate, syncDataListUpdate);
            for (Map.Entry<Integer, Integer> entry : updateIndexMap.entrySet()) {
                int syncResultIndex = entry.getKey();
                int updateListIndex = entry.getValue();

                boolean success = updateListIndex < updateResults.length && updateResults[updateListIndex] > 0;
                if (!success) {
                        Object[] failedParams = syncDataListUpdate.get(updateListIndex);
 
    logger.info("No rows updated for {}. Query: {} | Params: {}",
            syncTableName, queryUpdate, Arrays.toString(failedParams));
 
    String failedVanSerialNo = getVanSerialNo(failedParams, vanSerialIndex,
            syncResults.get(syncResultIndex));
    String conciseReason = "No matching row (0 rows updated)";

                    syncResults.set(syncResultIndex, new SyncResult(schemaName, syncTableName, failedVanSerialNo,
                            syncUploadDataDigester.getSyncedBy(), false, conciseReason));
                    updateSuccess = false;
                    overallSuccess = false;
                } else {
                    syncResults.set(syncResultIndex, new SyncResult(schemaName, syncTableName,
                            syncResults.get(syncResultIndex).getVanSerialNo(),
                            syncUploadDataDigester.getSyncedBy(), true, null));
                }
            }

        } catch (Exception e) {
            String mainErrorReason = extractMainErrorReason(e);
            logger.info("Batch update failed for table {}: {}", syncTableName, mainErrorReason, e);
            
            // Mark ALL updates as failed
            for (Map.Entry<Integer, Integer> entry : updateIndexMap.entrySet()) {
                int syncResultIndex = entry.getKey();
                int updateListIndex = entry.getValue();
                String vanSerialNo = getVanSerialNo(syncDataListUpdate.get(updateListIndex), vanSerialIndex,
                        syncResults.get(syncResultIndex));
                syncResults.set(syncResultIndex, new SyncResult(schemaName, syncTableName, vanSerialNo,
                        syncUploadDataDigester.getSyncedBy(), false, "UPDATE: " + mainErrorReason));
            }
            updateSuccess = false;
            overallSuccess = false;
        }
    }

    logger.info("Sync results for table {}: {}", syncTableName, syncResults);

    flagUpSyncedRecordsForDownSync(schemaName, syncTableName, syncResults, vanIDByResultIndex);

    return overallSuccess;
}

    private static final List<String> FACILITY_KEYED_TABLES = Arrays.asList("t_patientissue",
            "t_physicalstockentry", "t_stockadjustment", "t_saitemmapping", "t_stocktransfer", "t_patientreturn",
            "t_facilityconsumption", "t_indent", "t_indentorder", "t_indentissue", "t_itemstockentry",
            "t_itemstockexit");

    // MySQL error code for "Duplicate entry ... for key ..."
    private static final int MYSQL_DUPLICATE_ENTRY = 1062;

    /** A row of the insert batch, with what is needed to save it on its own. */
    static final class PendingInsert {
        final Object[] insertParams;
        final Object[] updateParams;
        final String vanSerialNo;
        final String vanID;
        final int syncFacilityID;

        PendingInsert(Object[] insertParams, Object[] updateParams, String vanSerialNo, String vanID,
                int syncFacilityID) {
            this.insertParams = insertParams;
            this.updateParams = updateParams;
            this.vanSerialNo = vanSerialNo;
            this.vanID = vanID;
            this.syncFacilityID = syncFacilityID;
        }
    }

    /** Parameters of getQueryToUpdateDataToServerDB: the column values, then VanSerialNo and VanID/SyncFacilityID. */
    private Object[] buildUpdateParams(Object[] values, String vanSerialNo, String syncTableName,
            Map<String, Object> cleanRecord, String vanID) {
        List<Object> updateParams = new ArrayList<>(Arrays.asList(values));
        updateParams.add(String.valueOf(vanSerialNo));
        if (FACILITY_KEYED_TABLES.contains(syncTableName.toLowerCase()) && cleanRecord.containsKey("SyncFacilityID"))
            updateParams.add(String.valueOf(cleanRecord.get("SyncFacilityID")));
        else
            updateParams.add(String.valueOf(vanID));
        return updateParams.toArray();
    }

    /**
     * Saves one row after its batch insert failed on a duplicate key: updates it when the row (same VanSerialNo and
     * VanID / SyncFacilityID) is already on central, otherwise inserts it. A duplicate of some other row (not this
     * van row) is still reported as a failure.
     */
    SyncResult insertOrUpdateRow(String schemaName, String tableName, String vanAutoIncColumnName,
            String serverColumns, String queryInsert, String queryUpdate, PendingInsert row, String syncedBy) {
        try {
            if (isRowOnCentral(schemaName, tableName, vanAutoIncColumnName, row))
                return updateExistingRow(schemaName, tableName, serverColumns, queryUpdate, row, syncedBy);

            int[] inserted = dataSyncRepositoryCentral.syncDataToCentralDB(schemaName, tableName, serverColumns,
                    queryInsert, java.util.Collections.singletonList(row.insertParams));
            boolean success = inserted.length > 0 && inserted[0] > 0;
            return new SyncResult(schemaName, tableName, row.vanSerialNo, syncedBy, success,
                    success ? null : "Insert failed (code: " + (inserted.length > 0 ? inserted[0] : "unknown") + ")");
        } catch (Exception e) {
            // the row arrived from another request between the check and the insert
            if (isDuplicateKey(e)) {
                try {
                    if (isRowOnCentral(schemaName, tableName, vanAutoIncColumnName, row))
                        return updateExistingRow(schemaName, tableName, serverColumns, queryUpdate, row, syncedBy);
                } catch (Exception again) {
                    e = again;
                }
            }
            logger.warn("Row VanSerialNo={} VanID={} of table {} not saved: {}", row.vanSerialNo, row.vanID,
                    tableName, e.getMessage());
            return new SyncResult(schemaName, tableName, row.vanSerialNo, syncedBy, false,
                    "INSERT: " + extractMainErrorReason(e));
        }
    }

    private boolean isRowOnCentral(String schemaName, String tableName, String vanAutoIncColumnName,
            PendingInsert row) {
        return dataSyncRepositoryCentral.checkRecordIsAlreadyPresentOrNot(schemaName, tableName, row.vanSerialNo,
                row.vanID, vanAutoIncColumnName, row.syncFacilityID) > 0;
    }

    private SyncResult updateExistingRow(String schemaName, String tableName, String serverColumns,
            String queryUpdate, PendingInsert row, String syncedBy) {
        logger.info("Row VanSerialNo={} VanID={} of table {} is already on central - updated, not inserted again",
                row.vanSerialNo, row.vanID, tableName);
        int[] updated = dataSyncRepositoryCentral.syncDataToCentralDB(schemaName, tableName, serverColumns,
                queryUpdate, java.util.Collections.singletonList(row.updateParams));
        boolean success = updated.length > 0 && updated[0] > 0;
        return new SyncResult(schemaName, tableName, row.vanSerialNo, syncedBy, success,
                success ? null : "No matching row (0 rows updated)");
    }

    static boolean isDuplicateKey(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof org.springframework.dao.DuplicateKeyException)
                return true;
            if (t instanceof java.sql.SQLException && ((java.sql.SQLException) t).getErrorCode() == MYSQL_DUPLICATE_ENTRY)
                return true;
        }
        return false;
    }

    /**
     * The van row is synced onto central's row found by business key (see VanKeyFallback): the normal update, same
     * columns and values, matched on central's id. vanSerialNo / vanID are written only when central's row has none.
     */
    private SyncResult syncOntoRowFoundByBusinessKey(String schemaName, String tableName, List<String> serverColumns,
            Object[] values, VanKeyFallback.Outcome found, String vanSerialNo, String vanID, String syncedBy) {
        String query = vanKeyFallback.updateQuery(schemaName, tableName, serverColumns, found.keyWrite());
        Object[] params = vanKeyFallback.updateParams(serverColumns, values, found.keyWrite(), vanSerialNo, vanID,
                found.centralId());
        try {
            int[] updated = dataSyncRepositoryCentral.syncDataToCentralDB(schemaName, tableName,
                    String.join(",", serverColumns), query, Collections.singletonList(params));
            if (updated.length == 1 && updated[0] > 0) {
                vanKeyFallback.logSynced(schemaName, tableName, found, vanSerialNo, vanID);
                return new SyncResult(schemaName, tableName, vanSerialNo, syncedBy, true, null);
            }
            return new SyncResult(schemaName, tableName, vanSerialNo, syncedBy, false,
                    "Central row " + found.centralId() + " (" + found.keyText()
                            + ") changed during sync; sent again on next upload");
        } catch (Exception e) {
            logger.error("Sync by business key failed for {} {}: {}", tableName, found.keyText(), e.getMessage(), e);
            return new SyncResult(schemaName, tableName, vanSerialNo, syncedBy, false,
                    "UPDATE: " + extractMainErrorReason(e));
        }
    }

    /**
     * m_synctabledetail maps van columns to server columns by position: the van's own ID (VanAutoIncColumnName,
     * e.g. BenVisitID, ItemStockEntryID) sits where the server list has VanSerialNo. Records are filled by name, so
     * without this VanSerialNo stays NULL: the row cannot be matched on the next upload (duplicates) and joins on
     * VanSerialNo break. Same for SyncFacilityID, which some van lists do not send: it is the row's store.
     */
    static void fillVanKeys(Map<String, Object> record, List<String> serverColumns, String vanAutoIncColumnName) {
        if (hasColumn(serverColumns, "VanSerialNo") && record.get("VanSerialNo") == null
                && vanAutoIncColumnName != null && record.get(vanAutoIncColumnName) != null) {
            record.put("VanSerialNo", record.get(vanAutoIncColumnName));
        }
        if (hasColumn(serverColumns, "SyncFacilityID") && record.get("SyncFacilityID") == null
                && record.get("FacilityID") != null) {
            record.put("SyncFacilityID", record.get("FacilityID"));
        }
    }

    /**
     * A van sends its own IDs in link columns (BenVisitID, PrescriptionID). On central those numbers belong to other
     * rows (other vans, central data): the link pointed to the wrong visit/prescription, or the foreign key rejected
     * the row. The link is replaced by the central ID of the row the van uploaded with that VanSerialNo. If that row
     * is not on central yet, the record is not saved (returned reason) and is sent again on the next upload.
     *
     * @return null when done, or the reason the record cannot be saved yet
     */
    String translateVanLinks(String schemaName, String tableName, Map<String, Object> record,
            List<String> serverColumns, String vanID) {
        Long centralVisitID = null; // the central visit this record was linked to, once BenVisitID is done
        for (Map.Entry<String, String[]> link : VAN_LINKS.entrySet()) {
            String column = link.getKey();
            String parentTable = link.getValue()[0];
            Object vanValue = record.get(column);
            if (vanValue == null || isZero(vanValue) || vanID == null || tableName.equalsIgnoreCase(parentTable)
                    || !hasColumn(serverColumns, column))
                continue;
            Long centralID = dataSyncRepositoryCentral.findCentralIdOfVanRow(schemaName, parentTable,
                    link.getValue()[1], vanValue, vanID);
            if (centralID == null && claimEmptyLabelsEnabled) {
                // the parent may be on central without its VanSerialNo (uploaded by central 3.8.x / 3.9.x)
                DataSyncRepositoryCentral.EmptyLabelClaim claim = dataSyncRepositoryCentral.claimEmptyLabelRow(
                        schemaName, parentTable, link.getValue()[1], vanValue, vanID, firstOf(record, "VisitCode", "visitCode"),
                        firstOf(record, "BeneficiaryRegID", "beneficiary_reg_id"), centralVisitID);
                if (claim != null && claim.reason() != null)
                    return "Linked " + parentTable + " (van ID " + vanValue + "): " + claim.reason();
                centralID = claim == null ? null : claim.centralId();
            }
            if (centralID == null)
                return "Linked " + parentTable + " (van ID " + vanValue + ") not on central yet; sent again on next upload";
            record.put(column, centralID);
            if ("BenVisitID".equals(column))
                centralVisitID = centralID;
        }
        return null;
    }

    /** 0 in a link column means "no linked row" (e.g. a Stop TB exam saved without a visit): nothing to translate. */
    private static boolean isZero(Object value) {
        String text = String.valueOf(value).trim();
        return text.equals("0") || text.equals("0.0");
    }

    /** Standard tables use VisitCode / BeneficiaryRegID, Stop TB tables visitCode / beneficiary_reg_id. */
    private static Object firstOf(Map<String, Object> record, String name, String stopTbName) {
        Object value = record.get(name);
        return value != null ? value : record.get(stopTbName);
    }

    /** Set by central on every uploaded row (see performGenericTableSync), whatever the van's list holds. */
    static final List<String> CENTRAL_SYNC_COLUMNS = List.of("SyncedDate", "SyncedBy");

    /**
     * The van's column list, plus SyncedDate / SyncedBy when the list lacks them and the central table has them.
     * Some camp laptops have a hand-made m_synctabledetail without these columns, so central's sync time was
     * dropped for their rows (AMM-2492). Lists that already hold them are returned unchanged.
     */
    private String withCentralSyncColumns(String schemaName, String tableName, String serverColumns) {
        if (serverColumns == null || serverColumns.isBlank() || !lacksAnyCentralSyncColumn(serverColumns))
            return serverColumns;
        try {
            return withCentralSyncColumns(serverColumns,
                    dataSyncRepositoryCentral.getColumnNamesLowerCase(schemaName, tableName));
        } catch (Exception e) {
            logger.warn("{}.{}: could not read central columns, sync time not added: {}", schemaName, tableName,
                    e.getMessage());
            return serverColumns;
        }
    }

    /**
     * Puts central's sync user and time on the row under every spelling the van's list uses: the Stop TB and form
     * tables list "Syncedby", and a map lookup is case-sensitive, so the van's own (empty) value was saved.
     */
    static void stampCentralSyncValues(Map<String, Object> record, List<String> serverColumns, String syncedBy,
            String syncedDate) {
        record.put("SyncedBy", syncedBy);
        record.put("SyncedDate", syncedDate);
        for (String column : serverColumns) {
            String name = column.trim();
            if (name.equalsIgnoreCase("SyncedBy"))
                record.put(name, syncedBy);
            else if (name.equalsIgnoreCase("SyncedDate"))
                record.put(name, syncedDate);
        }
    }

    static boolean lacksAnyCentralSyncColumn(String serverColumns) {
        List<String> columns = Arrays.asList(serverColumns.split(","));
        for (String name : CENTRAL_SYNC_COLUMNS) {
            if (!hasColumnIgnoreCase(columns, name))
                return true;
        }
        return false;
    }

    static String withCentralSyncColumns(String serverColumns, Set<String> centralColumnsLowerCase) {
        List<String> columns = Arrays.asList(serverColumns.split(","));
        StringBuilder result = new StringBuilder(serverColumns);
        for (String name : CENTRAL_SYNC_COLUMNS) {
            if (!hasColumnIgnoreCase(columns, name)
                    && centralColumnsLowerCase.contains(name.toLowerCase(Locale.ROOT)))
                result.append(',').append(name);
        }
        return result.toString();
    }

    private static boolean hasColumnIgnoreCase(List<String> columns, String name) {
        for (String column : columns) {
            if (column.trim().equalsIgnoreCase(name))
                return true;
        }
        return false;
    }

    private static boolean hasColumn(List<String> columns, String name) {
        for (String column : columns) {
            if (column.trim().equals(name))
                return true;
        }
        return false;
    }

    private void flagUpSyncedRecordsForDownSync(String schemaName, String tableName, List<SyncResult> syncResults,
            Map<Integer, String> vanIDByResultIndex) {
        if (!markDownSyncedOnUpSync || vanIDByResultIndex.isEmpty())
            return;

        List<Object[]> vanSerialNoAndVanID = new ArrayList<>();
        for (Map.Entry<Integer, String> entry : vanIDByResultIndex.entrySet()) {
            int index = entry.getKey();
            if (index >= syncResults.size())
                continue;

            SyncResult result = syncResults.get(index);
            if (result == null || !result.isSuccess() || result.getVanSerialNo() == null
                    || entry.getValue() == null || "null".equalsIgnoreCase(entry.getValue()))
                continue;

            vanSerialNoAndVanID.add(new Object[] { result.getVanSerialNo(), entry.getValue() });
        }

        if (!vanSerialNoAndVanID.isEmpty())
            getDownSyncDataFromCentral.markDownSyncedPostUpSync(schemaName, tableName, vanSerialNoAndVanID);
    }

    private String getVanSerialNo(Object[] record, int vanSerialIndex, SyncResult originalResult) {
        if (vanSerialIndex >= 0 && vanSerialIndex < record.length) {
            return String.valueOf(record[vanSerialIndex]);
        }
        return originalResult.getVanSerialNo() != null ? originalResult.getVanSerialNo() : "UNKNOWN";
    }

    // Helper method to extract concise but meaningful error message
    private String extractMainErrorReason(Exception e) {
        if (e == null) {
            return "Unknown error";
        }

        String message = e.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return e.getClass().getSimpleName();
        }

        // Extract key information based on common error patterns
        message = message.trim();

        // Handle SQL constraint violations - extract the key constraint info
        if (message.contains("Duplicate entry") && message.contains("for key")) {
            // Extract: "Duplicate entry 'value' for key 'constraint_name'"
            int keyStart = message.indexOf("for key '") + 9;
            int keyEnd = message.indexOf("'", keyStart);
            if (keyStart > 8 && keyEnd > keyStart) {
                return "Duplicate key: " + message.substring(keyStart, keyEnd);
            }
            return "Duplicate entry error";
        }

        // Handle column cannot be null
        if (message.contains("cannot be null")) {
            int colStart = message.indexOf("Column '") + 8;
            int colEnd = message.indexOf("'", colStart);
            if (colStart > 7 && colEnd > colStart) {
                return "Required field: " + message.substring(colStart, colEnd);
            }
            return "Required field missing";
        }

        // Handle data too long errors
        if (message.contains("Data too long for column")) {
            int colStart = message.indexOf("column '") + 8;
            int colEnd = message.indexOf("'", colStart);
            if (colStart > 7 && colEnd > colStart) {
                return "Data too long: " + message.substring(colStart, colEnd);
            }
            return "Data length exceeded";
        }

        // Handle foreign key constraint violations
        if (message.contains("foreign key constraint")) {
            if (message.contains("CONSTRAINT `")) {
                int constStart = message.indexOf("CONSTRAINT `") + 12;
                int constEnd = message.indexOf("`", constStart);
                if (constStart > 11 && constEnd > constStart) {
                    return "FK violation: " + message.substring(constStart, constEnd);
                }
            }
            return "Foreign key constraint failed";
        }

        // Handle connection/timeout issues
        if (message.toLowerCase().contains("timeout")) {
            return "Database connection timeout";
        }

        if (message.toLowerCase().contains("connection")) {
            return "Database connection failed";
        }

        // Handle table/schema issues
        if (message.contains("doesn't exist")) {
            return "Table/schema not found";
        }

        // For other cases, try to get the first meaningful part of the message
        // Split by common delimiters and take the first substantial part
        String[] parts = message.split("[;:|]");
        for (String part : parts) {
            part = part.trim();
            if (part.length() > 10 && part.length() <= 100) { // Reasonable length
                return part;
            }
        }

        // If message is short enough, return it as is
        if (message.length() <= 150) {
            return message;
        }

        // Otherwise, truncate to first 150 characters
        return message.substring(0, 150) + "...";
    }

    private String getQueryToInsertDataToServerDB(String schemaName, String tableName, String serverColumns) {
        String[] columnsArr = null;
        if (serverColumns != null)
            columnsArr = serverColumns.split(",");

        StringBuilder preparedStatementSetter = new StringBuilder();

        if (columnsArr != null && columnsArr.length > 0) {
            for (int i = 0; i < columnsArr.length; i++) {
                preparedStatementSetter.append("?");
                if (i < columnsArr.length - 1) {
                    preparedStatementSetter.append(", ");
                }
            }
        }

        StringBuilder queryBuilder = new StringBuilder("INSERT INTO ");
        queryBuilder.append(schemaName).append(".").append(tableName);
        queryBuilder.append("(");
        queryBuilder.append(serverColumns);
        queryBuilder.append(") VALUES (");
        queryBuilder.append(preparedStatementSetter);
        queryBuilder.append(")");
        return queryBuilder.toString();
    }

    public String getQueryToUpdateDataToServerDB(String schemaName, String serverColumns, String tableName) {
        String[] columnsArr = null;
        if (serverColumns != null)
            columnsArr = serverColumns.split(",");

        StringBuilder preparedStatementSetter = new StringBuilder();

        if (columnsArr != null && columnsArr.length > 0) {
            for (int i = 0; i < columnsArr.length; i++) {
                String column = columnsArr[i].trim();
                preparedStatementSetter.append(column).append(" = ?");
                if (i < columnsArr.length - 1) {
                    preparedStatementSetter.append(", ");
                }
            }
        }

        StringBuilder queryBuilder = new StringBuilder("UPDATE ");
        queryBuilder.append(schemaName).append(".").append(tableName);
        queryBuilder.append(" SET ");
        queryBuilder.append(preparedStatementSetter);
        queryBuilder.append(" WHERE VanSerialNo = ? ");

        if (Arrays.asList("t_patientissue", "t_physicalstockentry", "t_stockadjustment", "t_saitemmapping",
                "t_stocktransfer", "t_patientreturn", "t_facilityconsumption", "t_indent",
                "t_indentorder", "t_indentissue", "t_itemstockentry", "t_itemstockexit")
                .contains(tableName.toLowerCase())) {
            queryBuilder.append(" AND SyncFacilityID = ? ");
        } else {
            queryBuilder.append(" AND VanID = ? ");
        }
        logger.info("Test Query Builder: {}", queryBuilder.toString());
        return queryBuilder.toString();
    }

    // Helper to get information about failed records (for logging purposes)
    private String getFailedRecords(int[] results, List<Object[]> data) {
        logger.info("Inside get Failed Records");
        List<String> failedRecordsInfo = new ArrayList<>();
        for (int k = 0; k < results.length; k++) {
            // In Spring JDBC batchUpdate, a value of Statement.EXECUTE_FAILED or
            // Statement.SUCCESS_NO_INFO
            // usually indicates a failure or success without specific row count.
            // A common return value for success is 1 (for one row updated/inserted).
            if (results[k] < 1) { // Assuming 1 means success, and anything else (0, -2, etc.) means failure
                // Attempt to get some identifiable info from the failed record
                if (data.get(k).length > 0) {
                    failedRecordsInfo.add(
                            "Record at index " + k + " (VanSerialNo/ID: " + data.get(k)[data.get(k).length - 2] + ")");
                } else {
                    failedRecordsInfo.add("Record at index " + k + " (No identifiable info)");
                }
            }
        }
        logger.info("Failed records info: {}", failedRecordsInfo);
        return String.join("; ", failedRecordsInfo);
    }

}