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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The answer of the old POST /dataSyncActivity/van-to-server call, built from a finished run, for a Data Sync
 * screen that still calls it.
 */
public final class LegacyUploadResponse {

	public static final String NO_DATA = "No data to sync";

	private LegacyUploadResponse() {
	}

	/** The answer of the old POST /dataSyncActivity/diagnostic-documents-to-server call. */
	public static String documents(SyncRun run) {
		for (SyncRun.Item item : run.getItems()) {
			if (!SyncRun.STEP_DOCUMENTS.equals(item.getStep()))
				continue;
			if (item.getStatus() == SyncRun.ItemStatus.SKIPPED)
				return NO_DATA;
			String status = item.getStatus() == SyncRun.ItemStatus.DONE ? "success"
					: item.getStatus() == SyncRun.ItemStatus.PARTIAL ? "partial" : "failed";
			JSONObject response = new JSONObject();
			response.put("response", "success".equals(status) ? "Data sync completed successfully"
					: "Data sync completed with failures");
			response.put("schemaName", "db_iemr");
			response.put("tableName", "tb_diagnostic_document");
			response.put("status", status);
			response.put("totalRecords", item.getTotal());
			response.put("successfulRecords", item.getAccepted());
			response.put("failedRecords", item.getRejected());
			if (item.getFirstReason() != null)
				response.put("failureReasons", new JSONArray().put(item.getFirstReason()));
			return response.toString();
		}
		return NO_DATA;
	}

	/** The answer of the old GET /dataSyncActivity/autoSyncStatus call. */
	public static JSONObject autoStatus(boolean autoEnabled, boolean running, SyncRun lastRun,
			List<Map<String, Object>> failures) {
		JSONObject s = new JSONObject();
		s.put("enabled", autoEnabled);
		s.put("uploadEnabled", autoEnabled);
		s.put("uploadInProgress", running);
		s.put("masterDownloadEnabled", false);
		s.put("inventoryDownloadEnabled", false);
		s.put("lastUploadAt", lastRun == null ? 0 : lastRun.getFinishedAt());
		s.put("lastUploadResult", lastRun == null ? JSONObject.NULL : lastRun.getOutcome().name());
		s.put("lastMasterDownloadAt", 0);
		s.put("lastMasterDownloadResult", JSONObject.NULL);
		s.put("lastInventoryDownloadAt", 0);
		s.put("lastInventoryDownloadResult", JSONObject.NULL);
		s.put("lastError", lastRun == null || lastRun.getMessage() == null ? JSONObject.NULL : lastRun.getMessage());
		long failedRows = 0;
		for (Map<String, Object> f : failures)
			failedRows += ((Number) f.get("failedRows")).longValue();
		s.put("failedRows", failedRows);
		s.put("failures", new JSONArray(failures));
		return s;
	}

	public static String from(SyncRun run) {
		Map<Integer, List<SyncRun.Item>> byGroup = new LinkedHashMap<>();
		boolean hasData = false;
		for (SyncRun.Item item : run.getItems()) {
			if (!SyncRun.STEP_RECORDS.equals(item.getStep()) || item.getGroupId() == null)
				continue;
			byGroup.computeIfAbsent(item.getGroupId(), g -> new ArrayList<>()).add(item);
			hasData |= item.getStatus() != SyncRun.ItemStatus.SKIPPED;
		}
		if (!hasData)
			return NO_DATA;
		JSONArray groups = new JSONArray();
		boolean anyGroupFailed = false;
		for (Map.Entry<Integer, List<SyncRun.Item>> g : byGroup.entrySet()) {
			JSONArray tables = new JSONArray();
			int ok = 0, partial = 0, failed = 0;
			for (SyncRun.Item item : g.getValue()) {
				String status;
				switch (item.getStatus()) {
				case SKIPPED:
					status = "no_data";
					ok++;
					break;
				case DONE:
					status = "success";
					ok++;
					break;
				case PARTIAL:
					status = "partial";
					partial++;
					break;
				default:
					status = "failed";
					failed++;
				}
				JSONObject t = new JSONObject();
				t.put("tableName", item.getTableName());
				t.put("schemaName", item.getSchemaName());
				t.put("status", status);
				t.put("totalRecords", item.getTotal());
				t.put("successfulRecords", item.getAccepted());
				t.put("failedRecords", item.getRejected());
				if (item.getFirstReason() != null)
					t.put("failureReasons", new JSONArray().put(item.getFirstReason()));
				tables.put(t);
			}
			String groupStatus = failed == 0 && partial == 0 ? "completed"
					: failed == g.getValue().size() ? "failed" : "partial";
			anyGroupFailed |= "failed".equals(groupStatus);
			JSONObject group = new JSONObject();
			group.put("syncTableGroupID", g.getKey());
			group.put("syncTableGroupName", g.getValue().get(0).getGroupName());
			group.put("status", groupStatus);
			group.put("tables", tables);
			group.put("summary", new JSONObject().put("totalTables", g.getValue().size())
					.put("successfulTables", ok).put("partialTables", partial).put("failedTables", failed));
			groups.put(group);
		}
		JSONObject response = new JSONObject();
		response.put("response",
				anyGroupFailed ? "Data sync completed with failures" : "Data sync completed successfully");
		response.put("groupsProgress", groups);
		return response.toString();
	}
}
