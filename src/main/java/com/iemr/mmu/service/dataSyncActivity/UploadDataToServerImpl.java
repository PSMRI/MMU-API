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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Service;

import com.google.gson.Gson;
import com.iemr.mmu.data.syncActivity_syncLayer.DataSyncGroups;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncUtilityClass;
import com.iemr.mmu.repo.syncActivity_syncLayer.DataSyncGroupsRepo;
import com.iemr.mmu.repo.syncActivity_syncLayer.SyncUtilityClassRepo;

/***
 * Which tables a van uploads to the central server, and with which columns, from the sync group and sync table
 * masters. The upload itself is a step of the sync job
 * (com.iemr.mmu.service.dataSyncActivity.job.RecordUploadStep).
 */
@Service
@PropertySource("classpath:application.properties")
public class UploadDataToServerImpl implements UploadDataToServer {

    private Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

    // StopTB camp laptop: a table configured in several sync groups is uploaded only by its last group (see
    // skipTablesUploadedByLaterGroup)
    @Value("${stoptb.enforce.vanid:false}")
    private boolean stopTBLaptop;

    @Autowired
    private DataSyncGroupsRepo dataSyncGroupsRepo;

    @Autowired
    private SyncUtilityClassRepo syncutilityClassRepo;

    public boolean isStopTBLaptop() {
        return stopTBLaptop;
    }

    public List<DataSyncGroups> getDataSyncGroups() {
        List<DataSyncGroups> groups = dataSyncGroupsRepo.findByDeleted(false);
        return groups == null ? new ArrayList<>() : groups;
    }

    public List<SyncUtilityClass> getVanAndServerColumns(Integer groupID) throws Exception {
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
    public static String[] useRenamedColumns(String tableName, String vanColumns, String serverColumns,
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