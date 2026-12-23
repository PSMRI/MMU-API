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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.iemr.mmu.data.syncActivity_syncLayer.DataSyncGroups;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncUtilityClass;
import com.iemr.mmu.repo.login.MasterVanRepo;
import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;
import com.iemr.mmu.service.dataSyncActivity.UploadDataToServerImpl;

/**
 * Uploads the van's records to the central server: every sync group in order, every table of the group, in
 * pages read in key order and sent in batches.
 *
 * What happens to a batch:
 * - central accepts a record: it is marked uploaded (Processed = 'P'), unless it was edited after it was read
 * - central refuses a record: marked 'F' with central's reason and sent again on the next run; the table goes on
 * - central answers the whole batch with an error: the batch is marked 'F' with that error and the rest of the
 *   table is left for the next run
 * - no usable answer (no connection, timeout, gateway error): nothing is marked and the run stops
 *   ({@link SyncInterruptedException}); the rows go with the next run
 */
@Service
public class RecordUploadStep implements SyncStep {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	static final String BEN_ID_MAPPING_TABLE = "m_beneficiaryregidmapping";
	static final String DOCUMENT_TABLE = "tb_diagnostic_document";
	static final String NO_RESULT_FROM_CENTRAL = "The central server did not report a result for these records";

	@Value("${dataSyncUploadUrl}")
	private String dataSyncUploadUrl;

	@Value("${BATCH_SIZE}")
	private int batchSize;

	@Value("${sync.pageSize:500}")
	private int pageSize;

	@Autowired
	private UploadDataToServerImpl uploadTables;

	@Autowired
	private DataSyncRepository dataSyncRepository;

	@Autowired
	private MasterVanRepo masterVanRepo;

	@Autowired
	private CentralHttp centralHttp;

	private final Gson gson = new GsonBuilder().serializeNulls().create();

	/** One table of one sync group, with the column lists to use. */
	public static class UploadTable {
		final Integer groupId;
		final String groupName;
		final SyncUtilityClass table;
		String vanColumns;
		String serverColumns;
		String readError;
		SyncRun.Item item;

		UploadTable(Integer groupId, String groupName, SyncUtilityClass table) {
			this.groupId = groupId;
			this.groupName = groupName;
			this.table = table;
			this.vanColumns = table.getVanColumnName();
			this.serverColumns = table.getServerColumnName();
		}

		public String getSchemaName() {
			return table.getSchemaName();
		}

		public String getTableName() {
			return table.getTableName();
		}
	}

	@Override
	public String name() {
		return SyncRun.STEP_RECORDS;
	}

	/** Every table the upload covers, in upload order. Also used to count what is waiting. */
	public List<UploadTable> uploadTables() throws Exception {
		List<UploadTable> tables = new ArrayList<>();
		for (DataSyncGroups group : uploadTables.getDataSyncGroups()) {
			Integer groupId = group.getSyncTableGroupID();
			String groupName = group.getSyncTableGroupName() != null ? group.getSyncTableGroupName()
					: "Group " + groupId;
			for (SyncUtilityClass t : uploadTables.getVanAndServerColumns(groupId)) {
				UploadTable ut = new UploadTable(groupId, groupName, t);
				if (uploadTables.isStopTBLaptop()) {
					try {
						String[] columns = UploadDataToServerImpl.useRenamedColumns(t.getTableName(), ut.vanColumns,
								ut.serverColumns,
								dataSyncRepository.getTableColumns(t.getSchemaName(), t.getTableName()));
						ut.vanColumns = columns[0];
						ut.serverColumns = columns[1];
					} catch (Exception e) {
						ut.readError = e.getMessage();
					}
				}
				tables.add(ut);
			}
		}
		return tables;
	}

	@Override
	public void plan(SyncContext ctx) throws Exception {
		List<UploadTable> tables = uploadTables();
		for (UploadTable ut : tables) {
			int waiting = 0;
			if (ut.readError == null) {
				try {
					waiting = dataSyncRepository.countPendingUpload(ut.getSchemaName(), ut.getTableName());
				} catch (Exception e) {
					ut.readError = e.getMessage();
				}
			}
			ut.item = ctx.addItem(name(), ut.groupId, ut.groupName, ut.getSchemaName(), ut.getTableName(), waiting);
			if (ut.readError != null) {
				// one table that cannot be read must not stop the upload of the others; its rows stay as they
				// are and go on a later run
				logger.error("Upload of table {}.{} skipped: {}", ut.getSchemaName(), ut.getTableName(),
						ut.readError);
				ctx.finished(ut.item, SyncRun.ItemStatus.FAILED, "Table could not be read: " + ut.readError);
			}
		}
		ctx.setPlan(name(), tables);
	}

	@Override
	public void run(SyncContext ctx) throws SyncInterruptedException, SyncCancelledException, Exception {
		@SuppressWarnings("unchecked")
		List<UploadTable> tables = (List<UploadTable>) ctx.getPlan(name());
		if (tables == null)
			return;
		Integer facilityID = masterVanRepo.getFacilityID(ctx.getVanID());
		for (UploadTable ut : tables) {
			if (ut.readError != null)
				continue;
			if (ut.item.getTotal() == 0 && !recountAfterDocuments(ctx, ut))
				continue;
			ctx.checkCancelled();
			uploadTable(ctx, ut, facilityID);
		}
	}

	/**
	 * The document step, which runs before this one, writes a stored document's location on its row and sets the
	 * row to waiting. The plan counted that table before the documents went up, so it is counted again here.
	 */
	private boolean recountAfterDocuments(SyncContext ctx, UploadTable ut) {
		if (!DOCUMENT_TABLE.equalsIgnoreCase(ut.getTableName()))
			return false;
		try {
			int waiting = dataSyncRepository.countPendingUpload(ut.getSchemaName(), ut.getTableName());
			if (waiting > 0)
				ctx.report(ut.item, waiting, 0, 0);
			return waiting > 0;
		} catch (Exception e) {
			logger.warn("{}: not counted again after the document upload: {}", ut.getTableName(), e.getMessage());
			ctx.finished(ut.item, SyncRun.ItemStatus.FAILED, "Table could not be read: " + e.getMessage());
			return false;
		}
	}

	private void uploadTable(SyncContext ctx, UploadTable ut, Integer facilityID)
			throws SyncInterruptedException, SyncCancelledException {
		String schema = ut.getSchemaName();
		String table = ut.getTableName();
		String keyColumn = ut.table.getVanAutoIncColumnName();
		ctx.started(ut.item);
		String lastModColumn;
		try {
			lastModColumn = dataSyncRepository.autoLastModColumn(schema, table);
		} catch (Exception e) {
			// without knowing the column, a row edited during the upload could be marked as uploaded
			logger.error("Upload of table {}.{} skipped, its columns could not be read: {}", schema, table,
					e.getMessage());
			ctx.finished(ut.item, SyncRun.ItemStatus.FAILED, "Table could not be read: " + e.getMessage());
			return;
		}
		Object afterKey = null;
		String stopReason = null;
		while (stopReason == null) {
			List<Map<String, Object>> page;
			try {
				page = dataSyncRepository.getUploadPage(schema, table, ut.vanColumns, keyColumn, afterKey, pageSize,
						lastModColumn);
			} catch (Exception e) {
				logger.error("Upload of table {}.{} stopped, rows could not be read: {}", schema, table,
						e.getMessage());
				stopReason = "Table could not be read: " + e.getMessage();
				break;
			}
			if (page == null || page.isEmpty())
				break;
			if (page.get(0).get(keyColumn) == null) {
				// the page leaves out rows with an empty key, so a row without one means the column list does not
				// read the key column; nothing can be matched or marked
				logger.error("Upload of table {}.{} stopped: its column list does not include the key {}", schema,
						table, keyColumn);
				stopReason = "The upload column list of this table does not include its key " + keyColumn;
				break;
			}
			for (int from = 0; from < page.size() && stopReason == null; from += batchSize) {
				ctx.checkCancelled();
				List<Map<String, Object>> batch = page.subList(from, Math.min(from + batchSize, page.size()));
				stopReason = sendBatch(ctx, ut, facilityID, keyColumn, lastModColumn, batch);
			}
			afterKey = page.get(page.size() - 1).get(keyColumn);
			if (page.size() < pageSize || afterKey == null)
				break;
		}
		if (stopReason == null) {
			try {
				int withoutKey = dataSyncRepository.countPendingWithoutKey(schema, table, keyColumn);
				if (withoutKey > 0) {
					logger.warn("{}.{}: {} row(s) waiting have no {} and were not sent", schema, table, withoutKey,
							keyColumn);
					stopReason = withoutKey + " row(s) have no " + keyColumn + " and cannot be sent";
				}
			} catch (Exception e) {
				logger.debug("{}.{}: rows without key not counted: {}", schema, table, e.getMessage());
			}
		}
		if (stopReason != null && ut.item.getAccepted() == 0)
			ctx.finished(ut.item, SyncRun.ItemStatus.FAILED, stopReason);
		else if (stopReason != null)
			ctx.finished(ut.item, SyncRun.ItemStatus.PARTIAL, stopReason);
		else
			ctx.finished(ut.item);
		logger.info("Upload of {}.{}: {} accepted, {} not accepted, {} counted", schema, table,
				ut.item.getAccepted(), ut.item.getRejected(), ut.item.getTotal());
	}

	/**
	 * Sends one batch and marks its rows.
	 *
	 * @return null to go on with the table; a reason when the rest of the table is left for the next run
	 */
	private String sendBatch(SyncContext ctx, UploadTable ut, Integer facilityID, String keyColumn,
			String lastModColumn, List<Map<String, Object>> batch)
			throws SyncInterruptedException, SyncCancelledException {
		String schema = ut.getSchemaName();
		String table = ut.getTableName();
		List<Map<String, Object>> rows = new ArrayList<>(batch.size());
		Map<String, String> lastModByKey = new HashMap<>();
		List<String> keys = new ArrayList<>(batch.size());
		for (Map<String, Object> row : batch) {
			Map<String, Object> copy = new LinkedHashMap<>(row);
			Object lastMod = copy.remove(DataSyncRepository.LAST_MOD_ALIAS);
			String key = String.valueOf(row.get(keyColumn));
			keys.add(key);
			lastModByKey.put(key, lastMod == null ? "" : String.valueOf(lastMod));
			rows.add(copy);
		}
		Map<String, Object> request = new HashMap<>();
		request.put("schemaName", schema);
		request.put("tableName", table);
		request.put("vanAutoIncColumnName", keyColumn);
		request.put("serverColumns", ut.serverColumns);
		request.put("syncData", rows);
		request.put("syncedBy", ctx.getUser());
		if (facilityID != null)
			request.put("facilityID", facilityID);

		String body = centralHttp.post(dataSyncUploadUrl, gson.toJson(request), ctx);

		List<String> accepted = new ArrayList<>();
		// reason -> keys central refused for that reason
		Map<String, List<String>> refused = new LinkedHashMap<>();
		String stopReason = null;
		try {
			JSONObject obj = new JSONObject(body);
			int statusCode = obj.optInt("statusCode", 200);
			String errorMessage = obj.optString("errorMessage", "");
			JSONObject data = obj.optJSONObject("data");
			if (statusCode >= 400 || (!errorMessage.isEmpty() && !errorMessage.equalsIgnoreCase("Success"))) {
				// central answered, and its answer for the whole batch is an error
				String reason = errorMessage.isEmpty() ? "Central server error " + statusCode : errorMessage;
				refused.put(reason, new ArrayList<>(keys));
				stopReason = reason;
			} else if (data != null && data.has("records")) {
				JSONArray records = data.getJSONArray("records");
				Set<String> unanswered = new LinkedHashSet<>(keys);
				for (int i = 0; i < records.length(); i++) {
					JSONObject record = records.getJSONObject(i);
					String key = record.getString("vanSerialNo");
					// an answer about a row that was not in this batch changes nothing here
					if (!unanswered.remove(key))
						continue;
					if (record.getBoolean("success"))
						accepted.add(key);
					else
						refused.computeIfAbsent(record.optString("reason", "Unknown error"), r -> new ArrayList<>())
								.add(key);
				}
				if (!unanswered.isEmpty())
					// those rows stay as they are and go again; the table is not reported as done
					stopReason = "The central server did not answer for " + unanswered.size() + " of "
							+ keys.size() + " records";
			} else if (data != null && BEN_ID_MAPPING_TABLE.equalsIgnoreCase(table)) {
				String answer = data.optString("response", "");
				if (answer.toLowerCase().contains("success"))
					accepted.addAll(keys);
				else
					refused.put(answer.isEmpty() ? "Sync failed" : answer, new ArrayList<>(keys));
			} else {
				stopReason = NO_RESULT_FROM_CENTRAL;
			}
		} catch (JSONException e) {
			// not an answer about the records: nothing is marked
			throw new SyncInterruptedException("The central server sent an answer that could not be read");
		}

		String firstReason = stopReason;
		int rejected = 0;
		try {
			if (!accepted.isEmpty())
				dataSyncRepository.markUploaded(schema, table, keyColumn, accepted, lastModByKey, lastModColumn,
						ctx.getUser());
			for (Map.Entry<String, List<String>> r : refused.entrySet()) {
				dataSyncRepository.updateProcessedFlagInVan(schema, table, r.getValue(), keyColumn, ctx.getUser(),
						"F", r.getKey());
				rejected += r.getValue().size();
				if (firstReason == null)
					firstReason = r.getKey();
			}
		} catch (Exception e) {
			// central has the rows; they stay unmarked here and are sent again, which central accepts
			logger.error("{}.{}: rows sent but not marked: {}", schema, table, e.getMessage());
			stopReason = "Rows were sent but could not be marked: " + e.getMessage();
			firstReason = stopReason;
		}
		ctx.progress(ut.item, accepted.size(), rejected, firstReason);
		return stopReason;
	}
}
