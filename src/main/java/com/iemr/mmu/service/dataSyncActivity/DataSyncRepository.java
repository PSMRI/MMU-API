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

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import java.sql.PreparedStatement;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import com.iemr.mmu.data.syncActivity_syncLayer.SyncUtilityClass;
import com.iemr.mmu.repo.syncActivity_syncLayer.SyncUtilityClassRepo;
import com.iemr.mmu.utils.validator.SqlIdentifierValidator;

/***
 * 
 * @author NE298657
 *
 */

@Service
public class DataSyncRepository {
	@Autowired
	private DataSource dataSource;

	private JdbcTemplate jdbcTemplate;

	@Autowired
	private SyncUtilityClassRepo syncutilityClassRepo;

	private Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	private JdbcTemplate getJdbcTemplate() {
		return new JdbcTemplate(dataSource);

	}

	// STOP-855: a row that was created and deleted on this laptop before it was ever uploaded is not sent to
	// central. Stop TB OPD re-sends left lakhs of such deleted copies in these db_iemr tables.
	static final String SKIPPED_DELETED_REASON = "Skipped: deleted on this laptop before upload (STOP-855)";
	private static final String SKIP_SET = " SET processed = 'P', SyncFailureReason = ? WHERE Deleted = 1"
			+ " AND processed != 'P' AND SyncedDate IS NULL AND CentralID IS NULL";

	/**
	 * Fixed statement for each table in scope, null for any other table. Central never had these rows, so
	 * there is nothing to tell central. A row is still uploaded when it was ever tried before (SyncedDate
	 * set: central may have it and must learn of the delete) or when it came from central (CentralID set).
	 */
	private static String skipDeletedSql(String schema, String table) {
		if (!"db_iemr".equalsIgnoreCase(schema) || table == null) return null;
		switch (table.toLowerCase()) {
		case "t_prescription":
			return "UPDATE db_iemr.t_prescription" + SKIP_SET;
		case "t_prescribeddrug":
			return "UPDATE db_iemr.t_prescribeddrug" + SKIP_SET;
		case "t_benchiefcomplaint":
			return "UPDATE db_iemr.t_benchiefcomplaint" + SKIP_SET;
		default:
			return null;
		}
	}

	/**
	 * Marks rows deleted on this laptop before any upload attempt as processed, so they are not sent.
	 *
	 * @return rows marked, 0 for tables not in scope
	 */
	int skipRowsDeletedBeforeUpload(String schema, String table) {
		String sql = skipDeletedSql(schema, table);
		if (sql == null) return 0;
		int marked;
		try {
			marked = getJdbcTemplate().update(sql, SKIPPED_DELETED_REASON);
		} catch (org.springframework.dao.DataAccessException e) {
			// e.g. a laptop DB older than AMRIT-DB V121 (no CentralID): upload everything as before.
			logger.warn("{}.{}: STOP-855 deleted-row skip not applied: {}", schema, table, e.getMessage());
			return 0;
		}
		if (marked > 0) logger.info("{}.{}: {} row(s) deleted before upload marked processed, not sent", schema,
				table, marked);
		return marked;
	}

	// ---------------------------- Upload repository
	private static final Set<String> TABLES_UPLOADED_BY_FACILITY = Set.of("t_patientissue", "t_physicalstockentry",
			"t_stockadjustment", "t_saitemmapping", "t_stocktransfer", "t_patientreturn", "t_facilityconsumption",
			"t_indent", "t_indentorder", "t_indentissue", "t_itemstockentry", "t_itemstockexit");

	/** Marker column added to an upload page; removed before the rows are sent. */
	public static final String LAST_MOD_ALIAS = "__lastMod";

	private static final String LAST_MOD_FORMAT = "'%Y-%m-%d %H:%i:%s'";

	/**
	 * Which rows of a table are waiting to be uploaded. The page read, the pending counts on the Data Sync
	 * screen and the upload itself all use this one filter, so the numbers shown and the rows sent agree.
	 */
	static String uploadFilter(String table) {
		if (table != null && table.equalsIgnoreCase("m_beneficiaryregidmapping"))
			return " WHERE provisioned is true AND processed != 'P' AND vanID is not null ";
		if (table != null && TABLES_UPLOADED_BY_FACILITY.contains(table.toLowerCase()))
			return " WHERE processed != 'P' AND SyncFacilityID is not null  ";
		return " WHERE processed != 'P' AND vanID is not null ";
	}

	/** Rows of the table waiting to be uploaded (rows central rejected earlier are waiting too). */
	public int countPendingUpload(String schema, String table) {
		skipRowsDeletedBeforeUpload(schema, table);
		Integer count = getJdbcTemplate().queryForObject(countPendingQuery(schema, table).toString(), Integer.class);
		return count == null ? 0 : count;
	}

	/**
	 * Schema, table and column names cannot be bound as query parameters, so each of them is validated before it
	 * goes into the query.
	 */
	private static StringBuilder countPendingQuery(String schema, String table) {
		return new StringBuilder("SELECT COUNT(*) FROM ").append(SqlIdentifierValidator.validatedSchemaName(schema))
				.append(".").append(SqlIdentifierValidator.validatedTableName(table)).append(uploadFilter(table));
	}

	/**
	 * The table's last-modified column, when the database updates it by itself on every change
	 * (ON UPDATE CURRENT_TIMESTAMP). Null when the table has no such column.
	 */
	public String autoLastModColumn(String schema, String table) {
		List<String> found = getJdbcTemplate().queryForList(" SELECT COLUMN_NAME FROM information_schema.COLUMNS "
				+ " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME IN ('LastModDate', 'last_mod_date') "
				+ " AND LOWER(EXTRA) LIKE '%on update%' "
				+ " ORDER BY FIELD(COLUMN_NAME, 'LastModDate', 'last_mod_date') ", String.class, schema, table);
		return found.isEmpty() ? null : found.get(0);
	}

	/**
	 * Rows waiting to be uploaded that have no value in the table's sync key (for many tables VanSerialNo, which
	 * is filled after the insert). Such a row cannot be marked as uploaded, and central has no key to match it
	 * on, so sending it would create a new copy on every run. It is left out of the upload and reported.
	 */
	public int countPendingWithoutKey(String schema, String table, String keyColumn) {
		StringBuilder query = countPendingQuery(schema, table).append(" AND ")
				.append(SqlIdentifierValidator.validatedColumnName(keyColumn)).append(" IS NULL");
		Integer count = getJdbcTemplate().queryForObject(query.toString(), Integer.class);
		return count == null ? 0 : count;
	}

	/**
	 * One page of rows waiting to be uploaded, in key order.
	 *
	 * With a lastModColumn each row also carries its last-modified time as LAST_MOD_ALIAS, and a row changed in
	 * the second this statement starts is left for a later read: a second change in that same second would not
	 * move its last-modified time, and markUploaded could not tell that the row was edited after it was read.
	 * The comparison uses NOW() of the page statement itself, which sees the rows as they were when it started.
	 *
	 * @param afterKey null for the first page, then the key of the last row of the page before
	 */
	public List<Map<String, Object>> getUploadPage(String schema, String table, String columnNames, String keyColumn,
			Object afterKey, int limit, String lastModColumn) {
		String key = SqlIdentifierValidator.validatedColumnName(keyColumn);
		StringBuilder query = new StringBuilder(" SELECT ").append(columnNames);
		List<Object> params = new ArrayList<>();
		String lastMod = null;
		if (lastModColumn != null) {
			lastMod = "IFNULL(DATE_FORMAT(" + SqlIdentifierValidator.validatedColumnName(lastModColumn) + ", "
					+ LAST_MOD_FORMAT + "), '')";
			query.append(", ").append(lastMod).append(" AS ").append(LAST_MOD_ALIAS);
		}
		// a row without its key cannot be paged or marked, see countPendingWithoutKey
		query.append(" FROM ").append(SqlIdentifierValidator.validatedSchemaName(schema)).append(".")
				.append(SqlIdentifierValidator.validatedTableName(table)).append(uploadFilter(table)).append(" AND ")
				.append(key).append(" IS NOT NULL ");
		if (lastMod != null)
			query.append(" AND ").append(lastMod).append(" <> DATE_FORMAT(NOW(), ").append(LAST_MOD_FORMAT).append(") ");
		if (afterKey != null) {
			query.append(" AND ").append(key).append(" > ? ");
			params.add(afterKey);
		}
		query.append(" ORDER BY ").append(key).append(" LIMIT ").append(Math.max(1, limit));
		return getJdbcTemplate().queryForList(query.toString(), params.toArray());
	}

	/**
	 * Marks rows central accepted as uploaded. With a lastModColumn a row is marked only if its last-modified
	 * time is still the one read with the row: a row edited while its batch was on the way keeps its flag and
	 * goes up again with the edit.
	 *
	 * @param lastModByKey key value -> LAST_MOD_ALIAS value of the row, as read by getUploadPage
	 * @return rows marked
	 */
	public int markUploaded(String schema, String table, String keyColumn, List<String> keys,
			Map<String, String> lastModByKey, String lastModColumn, String user) {
		if (keys == null || keys.isEmpty())
			return 0;
		String key = SqlIdentifierValidator.validatedColumnName(keyColumn);
		List<Object> params = new ArrayList<>();
		params.add(new Timestamp(System.currentTimeMillis()));
		params.add(user);
		StringBuilder query = new StringBuilder("UPDATE ").append(SqlIdentifierValidator.validatedSchemaName(schema))
				.append(".").append(SqlIdentifierValidator.validatedTableName(table)).append(
				" SET processed = 'P', SyncedDate = ?, Syncedby = ? , SyncFailureReason = 'null' WHERE ").append(key)
				.append(" IN (").append(placeholders(keys.size())).append(")");
		params.addAll(keys);
		if (lastModColumn != null) {
			query.append(" AND CONCAT(").append(key).append(", '|', IFNULL(DATE_FORMAT(")
					.append(SqlIdentifierValidator.validatedColumnName(lastModColumn)).append(", ")
					.append(LAST_MOD_FORMAT).append("), '')) IN (").append(placeholders(keys.size())).append(")");
			for (String k : keys)
				params.add(k + "|" + (lastModByKey.get(k) == null ? "" : lastModByKey.get(k)));
		}
		return getJdbcTemplate().update(query.toString(), params.toArray());
	}

	private static String placeholders(int n) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < n; i++)
			sb.append(i == 0 ? "?" : ",?");
		return sb.toString();
	}

	public int updateProcessedFlagInVan(String schemaName, String tableName, List<String> vanSerialNos,
			String autoIncreamentColumn, String user, String status, String reason) throws Exception {
		jdbcTemplate = getJdbcTemplate();
		String query = "";

		logger.info("Updating processed flag in table: " + tableName + " for vanSerialNos: " + vanSerialNos);
	
		if (tableName != null && tableName.toLowerCase().equals("i_ben_flow_outreach")) {
			query = "UPDATE " + schemaName + "." + tableName
					+ " SET processed = ?, SyncedDate = ?, Syncedby = ? , SyncFailureReason = ? "
					+ "WHERE " + autoIncreamentColumn + " IN (" + String.join(",", vanSerialNos) + ")";
		} else {
			query = "UPDATE " + schemaName + "." + tableName
					+ " SET processed = ?, SyncedDate = ?, Syncedby = ? , SyncFailureReason = ? "
					+ "WHERE " + autoIncreamentColumn + " IN (" + String.join(",", vanSerialNos) + ")";
		}

		Timestamp syncedDate = new Timestamp(System.currentTimeMillis());
		// STOP-931: a reason longer than the column (VARCHAR(255) on some tables) failed this update
		// and stopped the whole upload; the full reason is logged by the caller.
		int updatedRows = jdbcTemplate.update(query, status, syncedDate, user, SyncFailureReason.fit(reason));
		return updatedRows;

	}

	/** Service line (MMU) of the van, used for an automatic master download. */
	public Integer getVanProviderServiceMapID(int vanID) {
		List<Integer> psm = getJdbcTemplate().queryForList(
				"SELECT ProviderServiceMapID FROM db_iemr.m_van WHERE VanID = ? AND Deleted = false", Integer.class,
				vanID);
		return psm.isEmpty() ? null : psm.get(0);
	}

	/**
	 * Rows central rejected on upload (Processed = 'F'), per sync table and reason. They are sent again on every
	 * upload until central accepts them.
	 */
	public List<Map<String, Object>> getSyncFailures() {
		jdbcTemplate = getJdbcTemplate();
		List<Map<String, Object>> result = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (SyncUtilityClass table : syncutilityClassRepo.findByDeletedOrderBySyncTableDetailID(false)) {
			if (Boolean.TRUE.equals(table.getIsMaster()) || table.getSchemaName() == null
					|| table.getTableName() == null)
				continue;
			String qualified = SqlIdentifierValidator.validatedSchemaName(table.getSchemaName()) + "."
					+ SqlIdentifierValidator.validatedTableName(table.getTableName());
			if (!seen.add(qualified.toLowerCase()))
				continue;
			try {
				List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT '" + table.getTableName()
						+ "' AS tableName, SyncFailureReason AS reason, COUNT(*) AS failedRows, DATE_FORMAT(MAX(SyncedDate), '%d-%m-%Y %H:%i') AS lastTried "
						+ "FROM " + qualified + " WHERE Processed = 'F' GROUP BY SyncFailureReason");
				result.addAll(rows);
			} catch (Exception e) {
				logger.warn("Sync failure check skipped for {}: {}", qualified, e.getMessage());
			}
		}
		return result;
	}

	// ---------------------------------- End of Upload repository

	// ---------------------------------- Download Repository

	/**
	 * Down-sync copies the beneficiary tables but not i_ben_flow_outreach, and the tab download
	 * (FLW-API getBeneficiaryData) only serves beneficiaries that have a worklist row. So a
	 * beneficiary registered elsewhere and down-synced here never reached this laptop's tabs.
	 * Creates the missing worklist row for this van's beneficiaries, filled as TM-API does at
	 * registration. Processed = 'P' so it is not uploaded back: central already has its own row.
	 */
	public int createMissingWorklistRows(int vanID, int providerServiceMapID) {
		jdbcTemplate = getJdbcTemplate();

		String village = "(SELECT h.%s FROM db_identity.i_beneficiarydetails_rmnch r "
				+ " JOIN db_identity.i_householddetails h ON h.houseoldId = r.houseoldId "
				+ " WHERE r.BeneficiaryRegID = bm.BenRegId LIMIT 1)";

		String insert = "INSERT INTO db_iemr.i_ben_flow_outreach "
				+ " (beneficiary_reg_id, beneficiary_id, visit_no, ben_name, ben_age, ben_dob, ben_gender, "
				+ "  ben_gender_val, ben_age_val, ben_phone_no, father_name, spouse_name, nurse_flag, doctor_flag, "
				+ "  pharmacist_flag, doctor_signature_flag, BenArrivedFlag, created_by, created_date, modified_by, "
				+ "  modified_date, registrationDate, districtID, district, villageID, village, "
				+ "  providerServiceMapID, vanID, Processed, deleted) "
				+ " SELECT * FROM ( SELECT bm.BenRegId, rg.BeneficiaryID, 1 AS visit_no, "
				+ "  TRIM(CONCAT_WS(' ', d.FirstName, NULLIF(d.MiddleName, ''), d.LastName)) AS ben_name, "
				+ "  CONCAT(TIMESTAMPDIFF(YEAR, d.DOB, bm.CreatedDate), ' years - ', "
				+ "         MOD(TIMESTAMPDIFF(MONTH, d.DOB, bm.CreatedDate), 12), ' months') AS ben_age, "
				+ "  d.DOB, d.Gender, d.GenderId, TIMESTAMPDIFF(YEAR, d.DOB, bm.CreatedDate) AS ben_age_val, "
				+ "  COALESCE(c.PreferredPhoneNum, c.PhoneNum1) AS phone, "
				+ "  COALESCE(d.FatherName, '') AS father, COALESCE(d.SpouseName, '') AS spouse, "
				+ "  1 AS nf, 0 AS df, 0 AS pf, 0 AS dsf, 0 AS baf, bm.CreatedBy, bm.CreatedDate AS cdate, "
				+ "  'downsync' AS mby, NOW() AS mdate, bm.CreatedDate AS rdate, "
				+ "  COALESCE(a.CurrDistrictId, a.PermDistrictId) AS districtID, "
				+ "  COALESCE(a.CurrDistrict, a.PermDistrict) AS district, "
				+ "  COALESCE(" + String.format(village, "villageid") + ", a.CurrVillageId, a.PermVillageId) AS villageID, "
				+ "  COALESCE(" + String.format(village, "village") + ", a.CurrVillage, a.PermVillage) AS village, "
				+ "  ? AS psm, bm.VanID, 'P' AS processed, 0 AS deleted "
				+ " FROM db_identity.i_beneficiarymapping bm "
				+ " JOIN db_identity.m_beneficiaryregidmapping rg ON rg.BenRegId = bm.BenRegId "
				+ " JOIN db_identity.i_beneficiarydetails d ON d.BeneficiaryDetailsId = bm.BenDetailsId "
				+ " LEFT JOIN db_identity.i_beneficiarycontacts c ON c.BenContactsID = bm.BenContactsId "
				+ " LEFT JOIN db_identity.i_beneficiaryaddress a ON a.BenAddressID = bm.BenAddressId "
				+ " WHERE bm.VanID = ? AND bm.Deleted = false "
				// the van can hold beneficiaries of other service lines; only its own get a row
				+ "   AND (SELECT r.ProviderServiceMapID FROM db_identity.i_beneficiarydetails_rmnch r "
				+ "        WHERE r.BeneficiaryRegID = bm.BenRegId LIMIT 1) = ? "
				+ "   AND NOT EXISTS (SELECT 1 FROM db_iemr.i_ben_flow_outreach f "
				+ "                   WHERE f.beneficiary_reg_id = bm.BenRegId) ) x "
				+ " WHERE x.villageID IS NOT NULL";

		int inserted = jdbcTemplate.update(insert, providerServiceMapID, vanID, providerServiceMapID);

		if (inserted > 0)
			// same convention as TM-API: VanSerialNo is the row's own id
			jdbcTemplate.update("UPDATE db_iemr.i_ben_flow_outreach SET VanSerialNo = ben_flow_id "
					+ " WHERE modified_by = 'downsync' AND VanSerialNo IS NULL");

		return inserted;
	}

	public int[] updateLatestMasterInLocal(String query, List<Object[]> syncDataList) {
		int[] i = null;
		// get JDBC template
		jdbcTemplate = getJdbcTemplate();
		// start batch insert/update
		i = jdbcTemplate.batchUpdate(query, syncDataList);

		return i;

	}

	// ---------------------------------- End of Download Repository

	// ---------------------------------- Down-Sync Repository (central -> local)

	public Map<String, String> getSyncGroupNamesByTable() {
		jdbcTemplate = getJdbcTemplate();

		String query = " SELECT LOWER(TRIM(s.TableName)) AS TableName, g.SyncTableGroupName "
				+ " FROM db_iemr.m_synctabledetail s "
				+ " JOIN db_iemr.m_synctablegroup g ON g.SyncTableGroupID = s.SyncTableGroupID "
				+ " WHERE IFNULL(s.Deleted, b'0') = b'0' AND IFNULL(g.Deleted, b'0') = b'0' "
				+ " AND s.TableName IS NOT NULL ";

		Map<String, String> groups = new LinkedHashMap<>();
		for (Map<String, Object> row : jdbcTemplate.queryForList(query)) {
			Object table = row.get("TableName");
			Object group = row.get("SyncTableGroupName");
			if (table != null && group != null)
				groups.putIfAbsent(String.valueOf(table), String.valueOf(group));
		}
		return groups;
	}

	public String resolveLastModColumn(String schema, String table) {
		jdbcTemplate = getJdbcTemplate();

		String query = " SELECT COLUMN_NAME FROM information_schema.COLUMNS "
				+ " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
				+ " AND COLUMN_NAME IN ('LastModDate', 'last_mod_date') "
				+ " ORDER BY FIELD(COLUMN_NAME, 'LastModDate', 'last_mod_date') ";

		List<String> found = jdbcTemplate.queryForList(query, String.class, schema, table);
		return (found == null || found.isEmpty()) ? null : found.get(0);
	}

	public Set<String> getTableColumns(String schema, String table) {
		jdbcTemplate = getJdbcTemplate();

		String query = " SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ";

		Set<String> columns = new HashSet<>();
		for (String c : jdbcTemplate.queryForList(query, String.class, schema, table))
			columns.add(c.toLowerCase());
		return columns;
	}

	public List<String> getDownSyncColumns(String schema, String table) {
		jdbcTemplate = getJdbcTemplate();

		String query = " SELECT COLUMN_NAME FROM information_schema.COLUMNS "
				+ " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
				+ " AND COLUMN_NAME NOT IN ('CentralID', 'DownSynced', 'DownSyncDate', 'DownSyncFailureReason', "
				+ " 'LastDownSyncDate', 'Processed', 'SyncFailureReason', 'SyncedBy', 'SyncedDate') "
				+ " ORDER BY COLUMN_NAME ";

		return jdbcTemplate.queryForList(query, String.class, schema, table);
	}

	public Map<String, Object> getLocalRecordForDownSync(String schema, String table, String autoIncColumnName,
			Object centralID, Object vanID, String lastModColumn, boolean preserveCentralPK) {
		if (centralID == null)
			return null;

		jdbcTemplate = getJdbcTemplate();
		// schema, table & column names cannot be bound as query parameters, so each of
		// them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String validPkColumn = SqlIdentifierValidator.validatedColumnName(autoIncColumnName);
		String validLastModColumn = SqlIdentifierValidator.validatedColumnName(lastModColumn);

		StringBuilder query = new StringBuilder(" SELECT ").append(validPkColumn).append(", CentralID, Processed, ")
				.append(validLastModColumn).append(" AS LastModDate, LastDownSyncDate FROM ").append(validSchema)
				.append(".").append(validTable);

		List<Object> params = new ArrayList<>();

		if (preserveCentralPK) {
			query.append(" WHERE ( CentralID = ? OR ").append(validPkColumn).append(" = ? ) ");
			params.add(centralID);
			params.add(centralID);
		} else {
			query.append(" WHERE CentralID = ? AND VanID = ? ");
			params.add(centralID);
			params.add(vanID);
		}

		List<Map<String, Object>> resultSet = jdbcTemplate.queryForList(query.toString(), params.toArray());
		if (resultSet == null || resultSet.isEmpty())
			return null;

		return resultSet.get(0);
	}

	/***
	 * Finds a row this van created itself, for a central row that the CentralID match missed. A row created on the
	 * laptop has no CentralID, so without this lookup down-sync inserts a second copy of the van's own record.
	 *
	 * The match is by VanSerialNo + VanID (VanSerialNo is the laptop's own key; older rows may have it empty, so the
	 * primary key is compared too). When central has no VanSerialNo for the row, a visit is matched by VisitCode +
	 * BeneficiaryRegID instead. Only rows not yet linked to another central row (CentralID IS NULL) are matched.
	 */
	public Map<String, Object> getOwnLocalRecordForDownSync(String schema, String table, String autoIncColumnName,
			Object vanSerialNo, Object vanID, Object visitCode, Object beneficiaryRegID, String lastModColumn) {
		if (vanID == null)
			return null;

		jdbcTemplate = getJdbcTemplate();
		// schema, table & column names cannot be bound as query parameters, so each of
		// them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String validPkColumn = SqlIdentifierValidator.validatedColumnName(autoIncColumnName);
		String validLastModColumn = SqlIdentifierValidator.validatedColumnName(lastModColumn);

		String select = " SELECT " + validPkColumn + ", CentralID, Processed, " + validLastModColumn
				+ " AS LastModDate, LastDownSyncDate FROM " + validSchema + "." + validTable
				+ " WHERE VanID = ? AND CentralID IS NULL AND ";

		List<Map<String, Object>> resultSet = null;
		if (vanSerialNo != null) {
			resultSet = jdbcTemplate.queryForList(select + " ( VanSerialNo = ? OR ( VanSerialNo IS NULL AND "
					+ validPkColumn + " = ? ) ) ORDER BY " + validPkColumn + " LIMIT 1 ", vanID, vanSerialNo,
					vanSerialNo);
		} else if (visitCode != null && beneficiaryRegID != null) {
			resultSet = jdbcTemplate.queryForList(
					select + " VisitCode = ? AND BeneficiaryRegID = ? ORDER BY " + validPkColumn + " LIMIT 1 ", vanID,
					visitCode, beneficiaryRegID);
		}

		if (resultSet == null || resultSet.isEmpty())
			return null;
		return resultSet.get(0);
	}

	/***
	 * Stamps the central key on a local row that was matched by its primary key, so
	 * the later runs of the down-sync find it on the CentralID match itself.
	 */
	public int stampCentralIDInLocal(String schema, String table, String autoIncColumnName, Object localID,
			Object centralID) {
		if (localID == null || centralID == null)
			return 0;

		jdbcTemplate = getJdbcTemplate();
		// schema, table & column names cannot be bound as query parameters, so each of
		// them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String validPkColumn = SqlIdentifierValidator.validatedColumnName(autoIncColumnName);

		String query = " UPDATE " + validSchema + "." + validTable + " SET CentralID = ? WHERE " + validPkColumn
				+ " = ? AND CentralID IS NULL ";

		return jdbcTemplate.update(query, centralID, localID);
	}

	public Long insertDownSyncRecordInLocal(final String query, final Object[] params) {
		jdbcTemplate = getJdbcTemplate();
		KeyHolder keyHolder = new GeneratedKeyHolder();

		jdbcTemplate.update(connection -> {
			PreparedStatement ps = connection.prepareStatement(query, PreparedStatement.RETURN_GENERATED_KEYS);
			for (int i = 0; i < params.length; i++) {
				ps.setObject(i + 1, params[i]);
			}
			return ps;
		}, keyHolder);

		Number key = keyHolder.getKey();
		return key != null ? key.longValue() : null;
	}

	public int updateDownSyncRecordInLocal(String query, Object[] params) {
		jdbcTemplate = getJdbcTemplate();
		return jdbcTemplate.update(query, params);
	}

	public int updateVanSerialNoInLocal(String schema, String table, String autoIncColumnName, Object localID) {
		jdbcTemplate = getJdbcTemplate();
		// schema, table & column names cannot be bound as query parameters, so each of
		// them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String validPkColumn = SqlIdentifierValidator.validatedColumnName(autoIncColumnName);

		String query = " UPDATE " + validSchema + "." + validTable + " SET VanSerialNo = ? WHERE "
				+ validPkColumn + " = ? ";
		return jdbcTemplate.update(query, localID, localID);
	}

	
	public Long resolveLocalIdForCentralValue(String schema, String table, String pkColumn, Object centralValue,
			Object vanID) {
		if (centralValue == null)
			return null;

		jdbcTemplate = getJdbcTemplate();
		// schema, table & column names cannot be bound as query parameters, so each of
		// them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String validPkColumn = SqlIdentifierValidator.validatedColumnName(pkColumn);
		String from = " FROM " + validSchema + "." + validTable + " WHERE ";

		Long resolved = queryForFirstLong(" SELECT " + validPkColumn + from + " CentralID = ? AND VanID = ? ",
				centralValue, vanID);
		if (resolved != null)
			return resolved;

		resolved = queryForFirstLong(" SELECT " + validPkColumn + from + " VanSerialNo = ? AND VanID = ? ",
				centralValue, vanID);
		if (resolved != null)
			return resolved;

		return queryForFirstLong(" SELECT " + validPkColumn + from + validPkColumn + " = ? AND VanID = ? ",
				centralValue, vanID);
	}

	public int countConflictsInLocal(String schema, String table, Object vanID) {
		jdbcTemplate = getJdbcTemplate();
		// schema & table cannot be bound as query parameters, so both are validated
		// before they are concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);

		String query = " SELECT COUNT(*) FROM " + validSchema + "." + validTable
				+ " WHERE VanID = ? AND Processed = 'F' AND SyncFailureReason = 'CONFLICT' ";
		Integer count = jdbcTemplate.queryForObject(query, Integer.class, vanID);
		return count == null ? 0 : count;
	}

	public List<Map<String, Object>> getForeignKeysOfTable(String schema, String table) {
		jdbcTemplate = getJdbcTemplate();
		String query = " SELECT k.CONSTRAINT_NAME, k.COLUMN_NAME AS CHILD_COLUMN,"
				+ " k.REFERENCED_TABLE_SCHEMA AS PARENT_SCHEMA, k.REFERENCED_TABLE_NAME AS PARENT_TABLE,"
				+ " k.REFERENCED_COLUMN_NAME AS PARENT_COLUMN "
				+ " FROM information_schema.KEY_COLUMN_USAGE k "
				+ " WHERE k.TABLE_SCHEMA = ? AND k.TABLE_NAME = ? AND k.REFERENCED_TABLE_NAME IS NOT NULL ";

		List<Map<String, Object>> foreignKeys = jdbcTemplate.queryForList(query, schema, table);
		if (foreignKeys == null)
			return new ArrayList<>();

		Map<String, Integer> columnsPerConstraint = new LinkedHashMap<>();
		for (Map<String, Object> foreignKey : foreignKeys) {
			columnsPerConstraint.merge(String.valueOf(foreignKey.get("CONSTRAINT_NAME")), 1, Integer::sum);
		}

		List<Map<String, Object>> singleColumn = new ArrayList<>();
		for (Map<String, Object> foreignKey : foreignKeys) {
			if (columnsPerConstraint.get(String.valueOf(foreignKey.get("CONSTRAINT_NAME"))) == 1)
				singleColumn.add(foreignKey);
		}
		return singleColumn;
	}

	public boolean isColumnNullable(String schema, String table, String column) {
		jdbcTemplate = getJdbcTemplate();
		List<String> nullable = jdbcTemplate.queryForList(
				" SELECT IS_NULLABLE FROM information_schema.COLUMNS "
						+ " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME = ? ",
				String.class, schema, table, column);
		return !nullable.isEmpty() && "YES".equalsIgnoreCase(nullable.get(0));
	}

	private Long queryForFirstLong(String query, Object... params) {
		List<Long> found = jdbcTemplate.queryForList(query, Long.class, params);
		return (found == null || found.isEmpty()) ? null : found.get(0);
	}

	public int markDownSyncConflictInLocal(String schema, String table, String autoIncColumnName, Object localID) {
		jdbcTemplate = getJdbcTemplate();
		// schema, table & column names cannot be bound as query parameters, so each of
		// them is validated before it is concatenated into the query
		String validSchema = SqlIdentifierValidator.validatedSchemaName(schema);
		String validTable = SqlIdentifierValidator.validatedTableName(table);
		String validPkColumn = SqlIdentifierValidator.validatedColumnName(autoIncColumnName);

		String query = " UPDATE " + validSchema + "." + validTable
				+ " SET Processed = 'F', SyncFailureReason = 'CONFLICT',"
				+ " DownSynced = 'F', DownSyncFailureReason = 'CONFLICT' WHERE " + validPkColumn
				+ " = ? ";
		return jdbcTemplate.update(query, localID);
	}

	// End of Down-Sync Repository


}