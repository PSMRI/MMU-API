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

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import com.iemr.mmu.data.syncActivity_syncLayer.DownSyncRecordAck;
import com.iemr.mmu.utils.validator.SqlIdentifierValidator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/***
 * 
 * @author NE298657
 *
 */

@Service
public class DataSyncRepositoryCentralDownload {
	@Autowired
	private DataSource dataSource;

	private JdbcTemplate jdbcTemplate;

	private JdbcTemplate getJdbcTemplate() {
		return new JdbcTemplate(dataSource);

	}
	
	private Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	private static final String DOWN_SYNC_TRANSACTIONAL = "TRANSACTIONAL";

	// VisitCode identifies one visit, so the laptop can find its own visit even without VanSerialNo
	private static final String VISIT_TABLE = "t_benvisitdetail";

	// Data Upload Repository
	public int checkRecordIsAlreadyPresentOrNot(String schemaName, String tableName, String vanSerialNo, String vanID,
			String vanAutoIncColumnName, int syncFacilityID) {
		jdbcTemplate = getJdbcTemplate();

		List<Object> params = new ArrayList<>();

		StringBuilder queryBuilder = new StringBuilder("SELECT ");
		queryBuilder.append(vanAutoIncColumnName);
		queryBuilder.append(" FROM ");
		queryBuilder.append(schemaName+"."+tableName);

		//params.add(vanAutoIncColumnName);
		//params.add(schemaName);
		//params.add(tableName);

		StringBuilder whereClause = new StringBuilder();
		whereClause.append(" WHERE ");
		whereClause.append("VanSerialNo = ?");
		params.add(vanSerialNo);

		if ((tableName.equalsIgnoreCase("t_patientissue") || tableName.equalsIgnoreCase("t_physicalstockentry")
				|| tableName.equalsIgnoreCase("t_stockadjustment") || tableName.equalsIgnoreCase("t_saitemmapping")
				|| tableName.equalsIgnoreCase("t_stocktransfer") || tableName.equalsIgnoreCase("t_patientreturn")
				|| tableName.equalsIgnoreCase("t_facilityconsumption") || tableName.equalsIgnoreCase("t_indent")
				|| tableName.equalsIgnoreCase("t_indentorder") || tableName.equalsIgnoreCase("t_indentissue")
				|| tableName.equalsIgnoreCase("t_itemstockentry") || tableName.equalsIgnoreCase("t_itemstockexit"))
				&& syncFacilityID > 0) {

			whereClause.append(" AND ");
			whereClause.append("SyncFacilityID = ?");
			params.add(syncFacilityID);

		}

		else {

			whereClause.append(" AND ");
			whereClause.append("VanID = ?");
			params.add(vanID);

		}

		queryBuilder.append(whereClause);
		String query = queryBuilder.toString();
		Object[] queryParams = params.toArray();
		List<Map<String, Object>> resultSet = jdbcTemplate.queryForList(query, queryParams);
		if (resultSet != null && resultSet.size() > 0)
			return 1;
		else
			return 0;
	}

	// Method for synchronization of data to central DB
	public int[] syncDataToCentralDB(String schema, String tableName, String serverColumns, String query,
			List<Object[]> syncDataList) {
		jdbcTemplate = getJdbcTemplate();
		if (query.startsWith("INSERT")) {
			for (int i = 0; i < syncDataList.size(); i++) {
				Object[] array = syncDataList.get(i);// Arrey 1

				if (query.startsWith("INSERT")) {
//					array = new Object[] {serverColumns, array };
					syncDataList.set(i, array);
				}
			}
		} else {
			for (int i = 0; i < syncDataList.size(); i++) {

				Object[] array = syncDataList.get(i);// Arrey 1
				String[] columnsArray = null;
				if(null != serverColumns)
				columnsArray = serverColumns.split(","); // arrey 2

				List<Object> Newarray = new ArrayList<>();

				int arrayIndex = 0;
				int columnsArrayIndex = 0;
				//Newarray.add(schema);
				//Newarray.add(tableName);
				//while (columnsArrayIndex < columnsArray.length || arrayIndex < array.length) {
					if (null != columnsArray && columnsArrayIndex < columnsArray.length) {
						Newarray.add(columnsArray[columnsArrayIndex]);
						columnsArrayIndex++;
					}

					/*
					 * if (arrayIndex < array.length) { Newarray.add(array); arrayIndex++; }
					 */
				//}

				// Convert Newarray back to an array
				//Object[] resultArray = Newarray.toArray(new Object[0]);
				syncDataList.set(i, array);

			}
		}
		// start batch insert/update
		int[] i = jdbcTemplate.batchUpdate(query, syncDataList);
		return i;

	}

	// End of Data Upload Repository

	public List<Map<String, Object>> getMasterDataFromTable(String schema, String table, String columnNames,
			String masterType, Timestamp lastDownloadDate, Integer vanID, Integer psmID) throws Exception {
		jdbcTemplate = getJdbcTemplate();
		List<Map<String, Object>> resultSetList =new ArrayList<>();
        String baseQuery = "";
		if (masterType != null) {
			if (lastDownloadDate != null) {
				if (masterType.equalsIgnoreCase("A")) {
					baseQuery += " SELECT " + columnNames + " FROM " + schema + "." + table
							+ " WHERE LastModDate >= ? ";
					resultSetList = jdbcTemplate.queryForList(baseQuery,lastDownloadDate);
					
				}
				else if (masterType.equalsIgnoreCase("V")) {
					baseQuery += " SELECT " + columnNames + " FROM " + schema + "." + table
							+ " WHERE LastModDate >= ? AND VanID = ? ";
					resultSetList = jdbcTemplate.queryForList(baseQuery,lastDownloadDate,vanID);
				}
				else if (masterType.equalsIgnoreCase("P")) {
					baseQuery += " SELECT " + columnNames + " FROM " + schema + "." + table
							+ " WHERE LastModDate >= ? AND ProviderServiceMapID = ? ";
					resultSetList = jdbcTemplate.queryForList(baseQuery,lastDownloadDate,psmID);
				}
			} else {
				if (masterType.equalsIgnoreCase("A")) {
					baseQuery += " SELECT " + columnNames + " FROM " + schema + "." + table;
					resultSetList = jdbcTemplate.queryForList(baseQuery);
				}
				else if (masterType.equalsIgnoreCase("V")) {
					baseQuery += " SELECT " + columnNames + " FROM " + schema + "." + table + " WHERE VanID = ? ";
					resultSetList = jdbcTemplate.queryForList(baseQuery,vanID);
				}
				else if (masterType.equalsIgnoreCase("P")) {
					baseQuery += " SELECT " + columnNames + " FROM " + schema + "." + table
							+ " WHERE ProviderServiceMapID = ? ";
					resultSetList = jdbcTemplate.queryForList(baseQuery,psmID);
				}
			}
		}
		logger.info("Select query central: " + baseQuery);
		logger.info("Last Downloaded Date " + lastDownloadDate);
		// Row count only: logging the rows of a large master (villages, 661k rows) exhausted the heap.
		logger.info("Rows returned: " + resultSetList.size());
		return resultSetList;
	}

	// End of Data Download Repository

	// ---------------------------------- Down-Sync Repository (central -> local)

	public String resolveLastModColumn(String schema, String table) {
		jdbcTemplate = getJdbcTemplate();

		String query = " SELECT COLUMN_NAME FROM information_schema.COLUMNS "
				+ " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
				+ " AND COLUMN_NAME IN ('LastModDate', 'last_mod_date') "
				+ " ORDER BY FIELD(COLUMN_NAME, 'LastModDate', 'last_mod_date') ";

		List<String> found = jdbcTemplate.queryForList(query, String.class, schema, table);
		return (found == null || found.isEmpty()) ? null : found.get(0);
	}

	 public List<Map<String, Object>> getDownSyncDataFromTable(String schema, String table, String columnNames,
			String tableType, Integer vanID, String lastModColumn, String pkColumn, Long lastFetchedID,
			Integer batchSize) throws Exception {
		jdbcTemplate = getJdbcTemplate();

		if (schema == null || table == null)
			throw new Exception("Invalid down-sync request. Schema/table info is missing");

		// schema, table & column names cannot be bound as query parameters, so each of
		// them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String columns = (columnNames == null || columnNames.trim().isEmpty()) ? " * "
				: SqlIdentifierValidator.validatedColumnList(columnNames);
		List<Map<String, Object>> resultSetList;

		if (DOWN_SYNC_TRANSACTIONAL.equalsIgnoreCase(tableType)) {
			if (vanID == null)
				throw new Exception(
						"Invalid down-sync request. VanID is mandatory for transactional table " + validTable);

			String validLastModColumn = SqlIdentifierValidator.validatedColumnName(lastModColumn);
			boolean paged = SqlIdentifierValidator.isValidIdentifier(pkColumn) && batchSize != null && batchSize > 0;

			StringBuilder query = new StringBuilder(" SELECT ").append(columns).append(" FROM ").append(validSchema)
					.append(".").append(validTable)
					.append(" WHERE VanID = ? AND ( DownSynced IS NULL OR DownSynced IN ('N', 'U', 'F') ")
					.append(" OR ( DownSynced = 'P' AND DownSyncDate IS NOT NULL AND ").append(validLastModColumn)
					.append(" > DownSyncDate ) ) ")
					.append(" AND ( DownSyncFailureReason IS NULL OR DownSyncFailureReason <> '")
					.append(DownSyncRecordAck.CONFLICT).append("' ) ");

			// a row the laptop uploaded (SyncedDate set) but whose VanSerialNo central never got cannot be matched
			// to the laptop's own row, so sending it back saves it there a second time. Visits are the exception:
			// the laptop matches them by VisitCode.
			if (!VISIT_TABLE.equalsIgnoreCase(validTable) && hasColumn(validSchema, validTable, "SyncedDate")
					&& hasColumn(validSchema, validTable, "VanSerialNo"))
				query.append(" AND NOT ( VanSerialNo IS NULL AND SyncedDate IS NOT NULL ) ");

			List<Object> params = new ArrayList<>();
			params.add(vanID);

			if (paged) {
				String validPkColumn = SqlIdentifierValidator.validatedColumnName(pkColumn);
				if (lastFetchedID != null) {
					query.append(" AND ").append(validPkColumn).append(" > ? ");
					params.add(lastFetchedID);
				}
				query.append(" ORDER BY ").append(validPkColumn).append(" LIMIT ").append(batchSize.intValue());
			}

			logger.info("Down-sync select query for {}.{} : {}", validSchema, validTable, query);
			resultSetList = jdbcTemplate.queryForList(query.toString(), params.toArray());
		} else {
			String query = " SELECT " + columns + " FROM " + validSchema + "." + validTable;
			logger.info("Down-sync select query for {}.{} : {}", validSchema, validTable, query);
			resultSetList = jdbcTemplate.queryForList(query);
		}

		logger.info("Down-sync record count for {}.{} : {}", validSchema, validTable, resultSetList.size());
		return resultSetList;
	}

	public int updateDownSyncFlagPostDownload(String schema, String table, String pkColumnName,
			List<DownSyncRecordAck> records) throws Exception {
		jdbcTemplate = getJdbcTemplate();

		if (schema == null || table == null || pkColumnName == null)
			throw new Exception("Invalid request. Schema/table/primary key info is missing");
		if (records == null || records.isEmpty())
			return 0;

		// schema, table & primary key column cannot be bound as query parameters, so
		// each of them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String validPkColumn = SqlIdentifierValidator.validatedColumnName(pkColumnName);

		String lastModColumn = resolveLastModColumn(schema, table);
		String holdLastModDate = lastModColumn == null ? ""
				: ", " + SqlIdentifierValidator.validatedColumnName(lastModColumn) + " = "
						+ SqlIdentifierValidator.validatedColumnName(lastModColumn) + " ";

		List<Object[]> successWithSerialNo = new ArrayList<>();
		List<Object[]> successWithoutSerialNo = new ArrayList<>();
		List<Object[]> failed = new ArrayList<>();
		List<Object[]> retryable = new ArrayList<>();

		for (DownSyncRecordAck record : records) {
			if (record == null || record.getCentralID() == null)
				continue;

			if (record.isSuccess()) {
				if (record.getVanSerialNo() != null)
					successWithSerialNo.add(new Object[] { record.getVanSerialNo(), record.getCentralID() });
				else
					successWithoutSerialNo.add(new Object[] { record.getCentralID() });
			} else if (record.isRetryable()) {
				retryable.add(new Object[] { record.getFailureReason(), record.getCentralID() });
			} else {
				failed.add(new Object[] { record.getFailureReason(), record.getCentralID() });
			}
		}

		int updatedRows = 0;

		if (!successWithSerialNo.isEmpty()) {
			logVanSerialNoMismatches(validSchema, validTable, validPkColumn, successWithSerialNo);
			// VanSerialNo is the link to the laptop's original row: only filled when empty, never overwritten
			String query = " UPDATE " + validSchema + "." + validTable
					+ " SET DownSynced = 'P', DownSyncDate = now(), DownSyncFailureReason = NULL,"
					+ " VanSerialNo = COALESCE(VanSerialNo, ?) " + holdLastModDate + " WHERE " + validPkColumn
					+ " = ? ";
			updatedRows += countUpdatedRows(jdbcTemplate.batchUpdate(query, successWithSerialNo));
		}

		if (!successWithoutSerialNo.isEmpty()) {
			String query = " UPDATE " + validSchema + "." + validTable
					+ " SET DownSynced = 'P', DownSyncDate = now(), DownSyncFailureReason = NULL " + holdLastModDate
					+ " WHERE " + validPkColumn + " = ? ";
			updatedRows += countUpdatedRows(jdbcTemplate.batchUpdate(query, successWithoutSerialNo));
		}

		if (!retryable.isEmpty()) {
			String query = " UPDATE " + validSchema + "." + validTable
					+ " SET DownSynced = 'U', DownSyncFailureReason = ? " + holdLastModDate + " WHERE " + validPkColumn
					+ " = ? ";
			updatedRows += countUpdatedRows(jdbcTemplate.batchUpdate(query, retryable));
		}

		if (!failed.isEmpty()) {
			String query = " UPDATE " + validSchema + "." + validTable
					+ " SET DownSynced = 'F', DownSyncFailureReason = ? " + holdLastModDate + " WHERE " + validPkColumn
					+ " = ? ";
			updatedRows += countUpdatedRows(jdbcTemplate.batchUpdate(query, failed));
		}

		logger.info("Down-sync flag updated for {}.{}. Records : {}, rows : {}", validSchema, validTable,
				records.size(), updatedRows);
		return updatedRows;
	}

	public int markDownSyncedPostUpSync(String schema, String table, List<Object[]> vanSerialNoAndVanID) {
		if (schema == null || table == null || vanSerialNoAndVanID == null || vanSerialNoAndVanID.isEmpty())
			return 0;

		jdbcTemplate = getJdbcTemplate();
		// schema & table cannot be bound as query parameters, so both are validated
		// before they are concatenated into the query
		String lastModColumn = resolveLastModColumn(schema, table);
		String holdLastModDate = lastModColumn == null ? ""
				: ", " + SqlIdentifierValidator.validatedColumnName(lastModColumn) + " = "
						+ SqlIdentifierValidator.validatedColumnName(lastModColumn) + " ";

		String query = " UPDATE " + SqlIdentifierValidator.validatedSchemaName(schema) + "."
				+ SqlIdentifierValidator.validatedTableName(table)
				+ " SET DownSynced = 'P', DownSyncDate = now(), DownSyncFailureReason = NULL " + holdLastModDate
				+ " WHERE VanSerialNo = ? AND VanID = ? ";
		return countUpdatedRows(jdbcTemplate.batchUpdate(query, vanSerialNoAndVanID));
	}

	private boolean hasColumn(String schema, String table, String column) {
		List<String> found = jdbcTemplate.queryForList(" SELECT COLUMN_NAME FROM information_schema.COLUMNS "
				+ " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME = ? ", String.class, schema, table,
				column);
		return found != null && !found.isEmpty();
	}

	/** Logs the acks whose VanSerialNo differs from the one central already holds; those are kept, not replaced. */
	private void logVanSerialNoMismatches(String schema, String table, String pkColumn, List<Object[]> serialNoAndID) {
		Map<Long, Long> ackedSerialNoByID = new java.util.HashMap<>();
		for (Object[] pair : serialNoAndID)
			ackedSerialNoByID.put(((Number) pair[1]).longValue(), ((Number) pair[0]).longValue());
		String placeHolders = String.join(", ", java.util.Collections.nCopies(ackedSerialNoByID.size(), "?"));

		List<Map<String, Object>> rows = jdbcTemplate.queryForList(" SELECT " + pkColumn + " AS id, VanSerialNo FROM "
				+ schema + "." + table + " WHERE VanSerialNo IS NOT NULL AND " + pkColumn + " IN ( " + placeHolders
				+ " ) ", ackedSerialNoByID.keySet().toArray());
		if (rows == null)
			return;

		int mismatches = 0;
		for (Map<String, Object> row : rows) {
			Long id = ((Number) row.get("id")).longValue();
			Long held = ((Number) row.get("VanSerialNo")).longValue();
			Long acked = ackedSerialNoByID.get(id);
			if (acked != null && !acked.equals(held)) {
				mismatches++;
				logger.warn("Down-sync ack for {}.{} id {} reports VanSerialNo {} but central holds {} - kept {}",
						schema, table, id, acked, held, held);
			}
		}
		if (mismatches > 0)
			logger.warn("Down-sync ack for {}.{}: {} VanSerialNo mismatch(es); the laptop may hold a duplicate row",
					schema, table, mismatches);
	}

	private int countUpdatedRows(int[] batchResult) {
		int count = 0;
		if (batchResult != null) {
			for (int rows : batchResult) {
				if (rows > 0)
					count += rows;
			}
		}
		return count;
	}

	// End of Down-Sync Repository
}
