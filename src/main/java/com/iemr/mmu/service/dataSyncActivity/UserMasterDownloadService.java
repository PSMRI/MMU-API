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

import java.sql.Connection;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.iemr.mmu.utils.validator.SqlIdentifierValidator;

/**
 * Writes central's user master to this laptop without giving one user's records to another (STOP-966).
 * <p>
 * The rows central sent go to a staging table first. Users created on the laptop get their right ID (see
 * {@link UserIdRemapPlan}) in m_user and in every table that stores a user ID, and only then central's rows are
 * written to m_user. All of that is one transaction: it is done completely or not at all.
 */
@Service
public class UserMasterDownloadService {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	static final String USER_TABLE = "m_user";
	static final String ROLE_MAPPING_TABLE = "m_userservicerolemapping";
	private static final String ROLE_MAPPINGS = "db_iemr.m_userservicerolemapping";
	private static final String ROLE_STAGING = "db_iemr.tmp_role_mapping_central";
	private static final String ROLE_MAP = "db_iemr.tmp_role_mapping_id_map";
	/** Role mappings of the laptop that make room get IDs from here on, far above central's. */
	private static final int LOCAL_ROLE_MAPPING_START = 100_000_000;
	private static final String VILLAGES = "Villageid";
	/** Where a user works, as far as it belongs to the villages. */
	private static final Set<String> LOCATION_COLUMNS = Set.of("villageid", "villagename", "blockid", "blockname",
			"districtid", "nikshaytuid", "nikshayfacilityid", "facilityid", "vanid");
	private static final String USERS = "db_iemr.m_user";
	private static final String STAGING = "db_iemr.tmp_m_user_central";
	private static final String MAP = "db_iemr.tmp_user_id_map";
	private static final String REMAP_LOG = "db_iemr.t_user_id_remap";
	private static final String REMAP_ROW_LOG = "db_iemr.t_user_id_remap_row";

	/** Unique in m_user besides the key. */
	private static final List<String> UNIQUE_COLUMNS = List.of("UserName", "EmployeeID", "AadhaarNo", "CZUserID");

	/** Fewer users than this share of the laptop's own means that central's list is not complete. */
	private static final int MIN_PERCENT_OF_LOCAL_USERS = 90;
	private static final int RESERVED_START = 100_000_000;

	/** Between old and new ID a row holds this plus a number; above every real ID. */
	private static final int TEMP_ID_START = 2_000_000_000;

	/**
	 * Columns that hold an m_user.UserID, in any table of db_iemr and db_identity. Most have no foreign key.
	 * Columns with a foreign key to m_user are found by it and need no entry here.
	 */
	private static final Set<String> USER_ID_COLUMNS = Set.of("userid", "user_id", "asha_id", "ashaid", "ashauserid",
			"supervisoruserid", "agentuserid", "supuserid", "authuserid", "assigneduserid", "allocateduserid",
			"receivinguserid", "callenduserid", "callreceiveduserid", "tcspecialistuserid", "specialistuserid",
			"doctoruserid", "authoruserid", "touserid", "receiver_user_id", "sender_user_id", "verifiedby_userid",
			"actor_user_id", "actoruserid", "grantee_user_id", "granteeuserid", "uploaded_by_user_id",
			"uploadedbyuserid");

	/** User IDs in columns whose name means something else in other tables. */
	private static final Set<String> MORE_USER_ID_COLUMNS = Set.of("t_benvisitdetail.doctorid",
			"t_benvisitdetail.nurseid", "t_benvisitdetail.labtechnicianid", "cdtf_visit_details.updated_by",
			"t_clinical_assessment_case.lockedby",
			"t_indent_request.storemanagerid", "t_form_response.officerid", "cm_consent.captured_by",
			"cm_consent.capturedby", "cm_consent_evidence.uploaded_by", "cm_consent_evidence.uploadedby",
			"cm_access_grant.approved_by", "cm_access_grant.approvedby", "cm_access_grant.reviewed_by",
			"cm_access_grant.reviewedby", "cm_access_grant.requested_by", "cm_access_grant.requestedby");

	/** Holds only user IDs, in spite of its name and type. */
	private static final String ASHA_PROFILE_USER_ID = "asha_profile.employee_id";

	/**
	 * Text columns where FLW-API writes the user ID. In other tables such a column holds the user name, which does
	 * not change. For requests of the tablet the "user name" of the login token is the user ID, so these can hold
	 * both: only a value that is exactly the old ID is changed. If that is a user name too, the download stops.
	 */
	private static final Set<String> TEXT_USER_ID_COLUMNS = Set.of("tb_screening.created_by",
			"tb_suspected.created_by", "t_benvisitdetail.createdby", "tb_confirmed_cases.created_by",
			"tb_confirmed_cases.modified_by", "tb_referral_follow_up.created_by", "tb_referral_follow_up.updated_by",
			"tb_referral_follow_up.synced_by", "tb_tpt_follow_up.created_by", "tb_tpt_follow_up.updated_by",
			"tb_diagnostic_order.created_by", "tb_diagnostic_order.modified_by",
			"tb_diagnostic_order.manually_entered_by", "tb_diagnostic_result.created_by",
			"tb_diagnostic_result.modified_by", "malaria_follow_up.modified_by", "general_checkup_followup.created_by",
			ASHA_PROFILE_USER_ID);

	/** Here ASHA_ID is the ID of the government's MCTS data, not a user of AMRIT. */
	private static final Set<String> NOT_OUR_USERS = Set.of("m_childstagging", "m_motherstaging", "t_childvaliddata",
			"t_childinvaliddata", "t_mothervalidrecord", "t_motherinvalidrecord");

	/**
	 * The database refuses every update of these tables, which would undo the whole change. They keep the old ID;
	 * the log of changed IDs tells who that was.
	 */
	private static final Set<String> READ_ONLY_TABLES = Set.of("t_inventory_audit");

	@Autowired
	private DataSource dataSource;

	@Autowired
	private RemappedUserSessions sessions;

	/**
	 * @param userIdsChanged at least one user of this laptop got another ID
	 * @param warnings       users that are not on central, one text per user
	 */
	public record Result(boolean userIdsChanged, List<String> warnings) {
	}

	/** A column that stores a user ID, with what is needed to change it. */
	private record UserIdColumn(String schema, String table, String column, List<String> key, boolean hasVanId,
			boolean uploaded, boolean text) {
		/** These names become part of a statement, so only plain identifiers are accepted. */
		UserIdColumn {
			schema = SqlIdentifierValidator.validatedSchemaName(schema);
			table = SqlIdentifierValidator.validatedTableName(table);
			column = SqlIdentifierValidator.validatedColumnName(column);
			key = key.stream().map(SqlIdentifierValidator::validatedColumnName).toList();
		}

		String qualifiedTable() {
			return "`" + schema + "`.`" + table + "`";
		}

		/** Condition for a row t that holds this ID of the map m. As text it must be the same, "7a" is not 7. */
		String holds(String mapColumn) {
			if (!text)
				return "t.`" + column + "` = m." + mapColumn;
			return "CAST(t.`" + column + "` AS BINARY) = CAST(m." + mapColumn + " AS BINARY)";
		}

		/** True when the column can hold a user name as well: "7" is then user ID 7 or the user named 7. */
		boolean canHoldUserName() {
			return text && !ASHA_PROFILE_USER_ID.equalsIgnoreCase(table + "." + column);
		}

		String valueOf(String mapColumn) {
			return text ? "CAST(m." + mapColumn + " AS CHAR)" : "m." + mapColumn;
		}
	}

	/** True when the master table stores user IDs of m_user, by its comma separated columns. */
	static boolean storesUserId(String tableName, String columns) {
		if (tableName == null || columns == null || USER_TABLE.equalsIgnoreCase(tableName.trim()))
			return false;
		return Arrays.stream(columns.split(",")).map(c -> c.replace("`", "").trim())
				.anyMatch(c -> isUserIdColumn(tableName.trim(), c));
	}

	private static boolean isUserIdColumn(String table, String column) {
		String t = table.toLowerCase(Locale.ROOT);
		String c = column.toLowerCase(Locale.ROOT);
		if (NOT_OUR_USERS.contains(t) || t.contains("bkp") || t.contains("backup"))
			return false;
		return USER_ID_COLUMNS.contains(c) || MORE_USER_ID_COLUMNS.contains(t + "." + c);
	}

	/**
	 * @param columns     comma separated m_user columns, in the order of the values of a row
	 * @param centralRows all users of central, not only the changed ones: a user missing here counts as not on
	 *                    central
	 * @throws UserMasterRejectedException when the list is not complete or somebody has to solve a conflict first, see
	 *                                     {@link UserIdRemapPlan}. Nothing is changed then
	 */
	public Result saveCentralUsers(String columns, List<Object[]> centralRows, Integer vanID) throws Exception {
		String columnList = SqlIdentifierValidator.validatedColumnList(columns == null ? null : columns.replace("`", ""));
		List<String> columnNames = Arrays.asList(columnList.split(", "));
		if (centralRows == null || centralRows.isEmpty())
			throw new UserMasterRejectedException("Central sent no users");
		if (!has(columnNames, "UserID") || !has(columnNames, "UserName"))
			throw new IllegalStateException("The user master is downloaded without UserID or UserName");
		checkRows(columnNames, centralRows);
		return save(columnNames, centralRows, vanID);
	}

	private static void checkRows(List<String> columns, List<Object[]> centralRows) {
		int id = indexOf(columns, "UserID");
		int name = indexOf(columns, "UserName");
		for (Object[] row : centralRows)
			if (row.length != columns.size() || isBlank(row[id]) || isBlank(row[name]))
				throw new UserMasterRejectedException("Central sent a user without user ID or user name"
						+ (row.length > id && !isBlank(row[id]) ? " (user ID " + row[id] + ")" : ""));
	}

	/** Users with a reserved ID are not counted: an earlier version gave those to users central does not have. */
	private static void checkCount(JdbcTemplate jdbc, int centralUsers) {
		Integer localUsers = jdbc.queryForObject("SELECT COUNT(*) FROM " + USERS + " WHERE UserID < "
				+ RESERVED_START, Integer.class);
		if (localUsers != null && centralUsers * 100L < (long) localUsers * MIN_PERCENT_OF_LOCAL_USERS)
			throw new UserMasterRejectedException("The user list of central is not complete: it has " + centralUsers
					+ " users, this laptop has " + localUsers);
	}

	private static void checkConflicts(UserIdRemapPlan plan) {
		if (!plan.getConflicts().isEmpty())
			throw new UserMasterRejectedException(String.join("; ", plan.getConflicts()));
	}

	private Result save(List<String> columns, List<Object[]> centralRows, Integer vanID) throws Exception {
		// one connection for all: temporary tables and foreign_key_checks belong to the connection
		try (Connection connection = dataSource.getConnection()) {
			SingleConnectionDataSource single = new SingleConnectionDataSource(connection, true);
			JdbcTemplate jdbc = new JdbcTemplate(single);
			TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(single));
			try {
				checkCount(jdbc, centralRows.size());
				transaction.executeWithoutResult(status -> fillStaging(jdbc, STAGING, USERS, columns, centralRows));
				UserIdRemapPlan plan = readPlan(jdbc, columns, false);
				checkConflicts(plan);
				if (plan.getMoves().isEmpty()) {
					transaction.executeWithoutResult(status -> {
						checkUnchanged(plan, readPlan(jdbc, columns, true));
						writeCentralUsers(jdbc, columns, plan);
					});
					return new Result(false, plan.getWarnings());
				}
				return new Result(true, remapAndWrite(jdbc, transaction, columns, plan, vanID));
			} finally {
				// the connection goes back to the pool
				jdbc.execute("SET SESSION foreign_key_checks = 1");
				jdbc.execute("DROP TEMPORARY TABLE IF EXISTS " + STAGING);
				jdbc.execute("DROP TEMPORARY TABLE IF EXISTS " + MAP);
			}
		}
	}

	/**
	 * Saves central's role mappings by their ID, without replacing a role that was made on the laptop and without
	 * leaving a user with the same role twice:
	 * <ol>
	 * <li>A role of the laptop whose ID central uses for another user or role gets another ID. A row created at the
	 * same time is central's own row, so central may replace it.</li>
	 * <li>A role of the laptop that central has with another ID gets central's ID, so it stays one row. If central's
	 * row is on the laptop already, the laptop's row is marked as deleted.</li>
	 * <li>Where central has no villages, those of the laptop are put into centralRows.</li>
	 * </ol>
	 * All of it is one transaction with the saving: otherwise a failed save would lose villages.
	 *
	 * @param saveQuery inserts or updates one row, with the columns as parameters
	 */
	public int[] saveRoleMappings(String columns, List<Object[]> centralRows, String saveQuery) throws Exception {
		if (centralRows == null || centralRows.isEmpty())
			return new int[0];
		List<String> columnNames = Arrays.asList(SqlIdentifierValidator
				.validatedColumnList(columns == null ? null : columns.replace("`", "")).split(", "));
		// without the villages, joining two rows would lose those of the row that is marked as deleted
		for (String needed : List.of("USRMappingID", "UserID", "RoleID", "ProviderServiceMapID", "CreatedDate", VILLAGES))
			if (!has(columnNames, needed))
				throw new UserMasterRejectedException("The role mappings must be downloaded with " + needed);
		try (Connection connection = dataSource.getConnection()) {
			SingleConnectionDataSource single = new SingleConnectionDataSource(connection, true);
			JdbcTemplate jdbc = new JdbcTemplate(single);
			TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(single));
			try {
				return transaction.execute(status -> {
					fillStaging(jdbc, ROLE_STAGING, ROLE_MAPPINGS, columnNames, centralRows);
					moveClashingRoleMappings(jdbc);
					joinRoleMappings(jdbc, columnNames, centralRows);
					return jdbc.batchUpdate(saveQuery, centralRows);
				});
			} finally {
				// the connection goes back to the pool
				jdbc.execute("SET SESSION foreign_key_checks = 1");
				jdbc.execute("DROP TEMPORARY TABLE IF EXISTS " + ROLE_STAGING);
				jdbc.execute("DROP TEMPORARY TABLE IF EXISTS " + ROLE_MAP);
			}
		}
	}

	private void moveClashingRoleMappings(JdbcTemplate jdbc) {
		List<Integer> clashing = jdbc.queryForList("SELECT l.USRMappingID FROM " + ROLE_MAPPINGS + " l JOIN "
				+ ROLE_STAGING + " c ON c.USRMappingID = l.USRMappingID WHERE NOT (l.UserID <=> c.UserID"
				+ " AND l.RoleID <=> c.RoleID AND l.ProviderServiceMapID <=> c.ProviderServiceMapID)"
				+ " AND NOT (l.CreatedDate <=> c.CreatedDate) ORDER BY l.USRMappingID FOR UPDATE", Integer.class);
		if (clashing.isEmpty())
			return;
		Integer highest = jdbc.queryForObject("SELECT GREATEST(" + LOCAL_ROLE_MAPPING_START
				+ ", (SELECT MAX(USRMappingID) FROM " + ROLE_MAPPINGS + "), (SELECT MAX(USRMappingID) FROM "
				+ ROLE_STAGING + "))", Integer.class);
		Map<Integer, Integer> newIds = new LinkedHashMap<>();
		for (Integer id : clashing)
			newIds.put(id, highest + newIds.size() + 1);
		changeRoleMappingIds(jdbc, newIds, true);
		logger.info("Role mappings of this laptop that got another ID, because central uses theirs: {}", newIds);
	}

	/** A role mapping of the laptop or of central. */
	private record RoleMapping(int id, String role, boolean deleted, Map<String, Object> values) {
		static RoleMapping of(Map<String, Object> row) {
			boolean complete = row.get("UserID") != null && row.get("RoleID") != null;
			return new RoleMapping(((Number) row.get("USRMappingID")).intValue(),
					complete ? row.get("UserID") + "|" + row.get("RoleID") + "|" + row.get("ProviderServiceMapID") : null,
					((Number) row.get("IsDeleted")).intValue() != 0, row);
		}

		Set<String> villages() {
			Object villages = values.get(VILLAGES);
			return villages == null ? Set.of()
					: Arrays.stream(villages.toString().split(",")).map(String::trim).filter(v -> !v.isEmpty())
							.collect(Collectors.toSet());
		}
	}

	private void joinRoleMappings(JdbcTemplate jdbc, List<String> columns, List<Object[]> centralRows) {
		List<String> location = columns.stream().filter(c -> LOCATION_COLUMNS.contains(c.toLowerCase(Locale.ROOT)))
				.toList();
		String select = "SELECT USRMappingID, UserID, RoleID, ProviderServiceMapID, IFNULL(Deleted, 0) + 0 AS IsDeleted"
				+ location.stream().map(c -> ", " + c).collect(Collectors.joining()) + " FROM ";
		Map<Integer, RoleMapping> central = new LinkedHashMap<>();
		for (Map<String, Object> row : jdbc.queryForList(select + ROLE_STAGING + " ORDER BY USRMappingID"))
			central.put(RoleMapping.of(row).id(), RoleMapping.of(row));
		Map<Integer, RoleMapping> local = new LinkedHashMap<>();
		for (Map<String, Object> row : jdbc.queryForList(select + ROLE_MAPPINGS + " WHERE UserID IN (SELECT UserID FROM "
				+ ROLE_STAGING + ") ORDER BY USRMappingID FOR UPDATE"))
			local.put(RoleMapping.of(row).id(), RoleMapping.of(row));
		// also those of users who are not in central's list
		Set<Integer> usedIds = new HashSet<>(jdbc.queryForList("SELECT l.USRMappingID FROM " + ROLE_MAPPINGS + " l JOIN "
				+ ROLE_STAGING + " c ON c.USRMappingID = l.USRMappingID FOR UPDATE", Integer.class));

		Map<Integer, Integer> takeCentralsId = new LinkedHashMap<>();
		Map<Integer, Integer> replaced = new LinkedHashMap<>();
		// central's row to the row of the laptop with its villages
		Map<Integer, RoleMapping> villagesFrom = new LinkedHashMap<>();
		for (RoleMapping c : central.values())
			// else central gave the row to another role, which has nothing to do with the villages it had here
			if (local.containsKey(c.id()) && c.role() != null && c.role().equals(local.get(c.id()).role()))
				villagesFrom.put(c.id(), local.get(c.id()));

		// the row with the most villages first: it is the one that stays
		List<RoleMapping> madeOnLaptop = local.values().stream()
				.filter(l -> l.role() != null && !l.deleted() && !central.containsKey(l.id()))
				.sorted(Comparator.comparingInt((RoleMapping l) -> -l.villages().size())).toList();
		for (RoleMapping l : madeOnLaptop) {
			List<RoleMapping> same = central.values().stream().filter(c -> !c.deleted() && l.role().equals(c.role()))
					.toList();
			if (same.isEmpty())
				continue;
			RoleMapping free = same.stream()
					.filter(c -> !usedIds.contains(c.id()) && !takeCentralsId.containsValue(c.id())).findFirst()
					.orElse(null);
			if (free != null) {
				takeCentralsId.put(l.id(), free.id());
				villagesFrom.put(free.id(), l);
				continue;
			}
			RoleMapping c = same.get(0);
			RoleMapping from = villagesFrom.get(c.id());
			if (c.villages().isEmpty() && (from == null || from.villages().isEmpty()))
				villagesFrom.put(c.id(), l);
			else if (c.villages().isEmpty() && !from.villages().containsAll(l.villages()))
				continue; // the laptop had this role twice, for different villages: none may be lost
			replaced.put(l.id(), c.id());
		}

		if (!takeCentralsId.isEmpty())
			changeRoleMappingIds(jdbc, takeCentralsId, true);
		if (!replaced.isEmpty()) {
			for (Map.Entry<Integer, Integer> row : replaced.entrySet())
				changeRoleMappingIds(jdbc, Map.of(row.getKey(), row.getValue()), false);
			jdbc.update("UPDATE " + ROLE_MAPPINGS + " SET Deleted = b'1' WHERE USRMappingID IN (" + ids(replaced.keySet())
					+ ")");
		}
		if (!takeCentralsId.isEmpty() || !replaced.isEmpty())
			logger.info("Role mappings that central has too: got central's ID {}, deleted for central's row {}",
					takeCentralsId, replaced);
		keepVillages(columns, location, centralRows, central, villagesFrom);
	}

	/** Central's row without villages would clear those of the laptop. */
	private static void keepVillages(List<String> columns, List<String> location, List<Object[]> centralRows,
			Map<Integer, RoleMapping> central, Map<Integer, RoleMapping> villagesFrom) {
		int idColumn = indexOf(columns, "USRMappingID");
		for (Object[] row : centralRows) {
			int id = Integer.parseInt(String.valueOf(row[idColumn]));
			RoleMapping c = central.get(id);
			RoleMapping from = villagesFrom.get(id);
			if (from == null || c.deleted() || !c.villages().isEmpty() || from.villages().isEmpty())
				continue;
			for (String column : location)
				if (isBlank(row[indexOf(columns, column)]))
					row[indexOf(columns, column)] = from.values().get(column);
		}
	}

	/** @param inRoleMappings false to change only the tables that refer to a role mapping */
	private static void changeRoleMappingIds(JdbcTemplate jdbc, Map<Integer, Integer> newIds, boolean inRoleMappings) {
		jdbc.execute("DROP TEMPORARY TABLE IF EXISTS " + ROLE_MAP);
		jdbc.execute("CREATE TEMPORARY TABLE " + ROLE_MAP + " (OldID INT PRIMARY KEY, NewID INT NOT NULL UNIQUE)");
		jdbc.batchUpdate("INSERT INTO " + ROLE_MAP + " (OldID, NewID) VALUES (?, ?)",
				newIds.entrySet().stream().map(e -> new Object[] { e.getKey(), e.getValue() }).toList());
		jdbc.execute("SET SESSION foreign_key_checks = 0");
		for (String table : tablesWithRoleMappingId(jdbc))
			if (inRoleMappings || !table.toLowerCase(Locale.ROOT).contains("`" + ROLE_MAPPING_TABLE + "`"))
				jdbc.update("UPDATE " + table + " t JOIN " + ROLE_MAP
						+ " m ON t.USRMappingID = m.OldID SET t.USRMappingID = m.NewID");
		jdbc.execute("SET SESSION foreign_key_checks = 1");
	}

	/** m_userservicerolemapping itself and the tables that refer to it, some without a foreign key. */
	private static List<String> tablesWithRoleMappingId(JdbcTemplate jdbc) {
		return jdbc.query("SELECT c.TABLE_SCHEMA, c.TABLE_NAME FROM"
				+ " information_schema.COLUMNS c JOIN information_schema.TABLES b ON b.TABLE_SCHEMA = c.TABLE_SCHEMA"
				+ " AND b.TABLE_NAME = c.TABLE_NAME WHERE c.TABLE_SCHEMA IN ('db_iemr', 'db_identity')"
				+ " AND b.TABLE_TYPE = 'BASE TABLE' AND LOWER(c.COLUMN_NAME) = 'usrmappingid'"
				+ " AND LOWER(c.TABLE_NAME) NOT LIKE '%bkp%' AND LOWER(c.TABLE_NAME) NOT LIKE '%backup%'",
				(rs, n) -> "`" + SqlIdentifierValidator.validatedSchemaName(rs.getString(1)) + "`.`"
						+ SqlIdentifierValidator.validatedTableName(rs.getString(2)) + "`");
	}

	/** @return the warnings */
	private List<String> remapAndWrite(JdbcTemplate jdbc, TransactionTemplate transaction, List<String> columns,
			UserIdRemapPlan plan, Integer vanID) {
		String runId = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS"));
		String backup = "db_iemr.m_user_backup_" + runId;
		// MySQL commits when it creates a table, so these are made before the transaction
		createLogTables(jdbc);
		List<UserIdColumn> userIdColumns = findUserIdColumns(jdbc);
		List<String> userNames = userNames(jdbc, plan.getMoves().keySet());
		Set<Integer> userIds = new LinkedHashSet<>(plan.getMoves().keySet());
		userIds.addAll(plan.getMoves().values());
		boolean done = false;
		jdbc.execute("CREATE TABLE " + backup + " AS SELECT * FROM " + USERS);
		try {
			// logged out before, so that nothing is sent with the old ID anymore, and after, for a login in between
			endSessionsBefore(userNames, userIds);
			transaction.executeWithoutResult(status -> {
				checkUnchanged(plan, readPlan(jdbc, columns, true));
				fillMap(jdbc, plan.getMoves());
				jdbc.update("INSERT INTO " + REMAP_LOG + " (RunID, VanID, UserName, OldUserID, NewUserID)"
						+ " SELECT ?, ?, u.UserName, m.OldID, m.NewID FROM " + MAP + " m JOIN " + USERS
						+ " u ON u.UserID = m.OldID", runId, vanID);
				jdbc.execute("SET SESSION foreign_key_checks = 0");
				for (UserIdColumn column : userIdColumns)
					moveUserIds(jdbc, column, runId, vanID);
				moveUsers(jdbc);
				jdbc.execute("SET SESSION foreign_key_checks = 1");
				writeCentralUsers(jdbc, columns, plan);
				downloadMappingsInFull(jdbc);
			});
			done = true;
		} finally {
			if (!done)
				// rolled back: m_user is as it was, the copy is not needed
				jdbc.execute("DROP TABLE IF EXISTS " + backup);
		}
		logger.info("User master: {} user(s) got a new UserID, old and new IDs in {} (RunID {}), users before it in {}",
				plan.getMoves().size(), REMAP_LOG, runId, backup);
		List<String> warnings = new ArrayList<>(plan.getWarnings());
		try {
			sessions.end(userNames, userIds);
		} catch (RuntimeException e) {
			logger.error("Logins made during the change of user IDs were not ended", e);
			warnings.add("Log these users out, their user ID was changed: " + String.join(", ", userNames));
		}
		return warnings;
	}

	/** Without it an old token could be used as the next owner of the ID, so no ID is changed then. */
	private void endSessionsBefore(List<String> userNames, Set<Integer> userIds) {
		try {
			sessions.end(userNames, userIds);
		} catch (RuntimeException e) {
			logger.error("The logins of users whose ID changes were not ended", e);
			throw new UserMasterRejectedException("Users whose ID must change could not be logged out, so no user was"
					+ " changed. Check that Redis is running and run Download Masters again");
		}
	}

	private List<String> userNames(JdbcTemplate jdbc, Set<Integer> userIds) {
		return jdbc.queryForList("SELECT UserName FROM " + USERS + " WHERE UserName IS NOT NULL AND UserID IN ("
				+ ids(userIds) + ")", String.class);
	}

	private static void fillStaging(JdbcTemplate jdbc, String staging, String table, List<String> columns,
			List<Object[]> centralRows) {
		jdbc.execute("DROP TEMPORARY TABLE IF EXISTS " + staging);
		jdbc.execute("CREATE TEMPORARY TABLE " + staging + " LIKE " + table);
		jdbc.batchUpdate("INSERT INTO " + staging + " (" + String.join(", ", columns) + ") VALUES ("
				+ columns.stream().map(c -> "?").collect(Collectors.joining(", ")) + ")", centralRows);
	}

	private UserIdRemapPlan readPlan(JdbcTemplate jdbc, List<String> columns, boolean lockUsers) {
		// not sent by central: the staging table has the current time there, which says nothing about the user
		String created = has(columns, "CreatedDate") ? "CAST(CreatedDate AS CHAR)" : "NULL";
		return UserIdRemapPlan.build(readUsers(jdbc, USERS, created, lockUsers),
				readUsers(jdbc, STAGING, created, false));
	}

	private List<UserIdRemapPlan.User> readUsers(JdbcTemplate jdbc, String table, String created,
			boolean lock) {
		return jdbc.query("SELECT UserID, UserName, EmployeeID, " + created + " AS Created FROM " + table
				+ " ORDER BY UserID" + (lock ? " FOR UPDATE" : ""),
				(rs, n) -> new UserIdRemapPlan.User(rs.getInt("UserID"), rs.getString("UserName"),
						rs.getString("EmployeeID"), rs.getString("Created")));
	}

	/** The backup was made for the first plan, so the one under the lock must be the same. */
	private static void checkUnchanged(UserIdRemapPlan before, UserIdRemapPlan underLock) {
		checkConflicts(underLock);
		if (!before.getMoves().equals(underLock.getMoves()) || !before.getKept().equals(underLock.getKept()))
			throw new IllegalStateException("Users of this laptop were changed meanwhile, download the masters again");
	}

	private void fillMap(JdbcTemplate jdbc, Map<Integer, Integer> moves) {
		jdbc.execute("DROP TEMPORARY TABLE IF EXISTS " + MAP);
		jdbc.execute("CREATE TEMPORARY TABLE " + MAP
				+ " (OldID INT PRIMARY KEY, TempID INT NOT NULL UNIQUE, NewID INT NOT NULL UNIQUE,"
				+ " IsUserName TINYINT NOT NULL DEFAULT 0)");
		List<Object[]> rows = new ArrayList<>();
		for (Map.Entry<Integer, Integer> move : moves.entrySet())
			rows.add(new Object[] { move.getKey(), TEMP_ID_START + rows.size(), move.getValue() });
		jdbc.batchUpdate("INSERT INTO " + MAP + " (OldID, TempID, NewID) VALUES (?, ?, ?)", rows);
		for (String users : List.of(USERS, STAGING))
			jdbc.update("UPDATE " + MAP + " m JOIN " + users
					+ " u ON CAST(TRIM(u.UserName) AS BINARY) = CAST(m.OldID AS BINARY) SET m.IsUserName = 1");
	}

	/**
	 * Changes one column in two rounds, old to temporary to new: the new ID of one user can be the old ID of
	 * another. Rows of other vans came from central and hold central's IDs already. A changed row that was
	 * uploaded is queued again, so central gets the new ID as well.
	 */
	private void moveUserIds(JdbcTemplate jdbc, UserIdColumn c, String runId, Integer vanID) {
		String column = "t.`" + c.column() + "`";
		String ownRows = c.hasVanId() ? " WHERE (t.VanID IS NULL OR t.VanID IN (0, ?))" : "";
		Object[] van = c.hasVanId() ? new Object[] { vanID } : new Object[0];
		List<Object> logValues = new ArrayList<>(List.of(runId, c.schema(), c.table(), c.column()));
		if (c.hasVanId())
			logValues.add(vanID);
		if (c.canHoldUserName())
			checkNotAlsoAUserName(jdbc, c, ownRows, van);
		String rowKey = c.key().isEmpty() ? "NULL"
				: "CONCAT_WS(',', " + c.key().stream().map(k -> "t.`" + k + "`").collect(Collectors.joining(", ")) + ")";
		int rows = jdbc.update("INSERT INTO " + REMAP_ROW_LOG
				+ " (RunID, SchemaName, TableName, ColumnName, RowKey, OldUserID, NewUserID) SELECT ?, ?, ?, ?, " + rowKey
				+ ", m.OldID, m.NewID FROM " + c.qualifiedTable() + " t JOIN " + MAP + " m ON " + c.holds("OldID")
				+ ownRows, logValues.toArray());
		if (rows == 0)
			return;
		jdbc.update("UPDATE " + c.qualifiedTable() + " t JOIN " + MAP + " m ON " + c.holds("OldID") + " SET " + column
				+ " = " + c.valueOf("TempID") + ownRows, van);
		jdbc.update("UPDATE " + c.qualifiedTable() + " t JOIN " + MAP + " m ON " + c.holds("TempID") + " SET " + column
				+ " = " + c.valueOf("NewID") + (c.uploaded() ? ", t.Processed = 'N'" : ""));
	}

	/** Whose record it is cannot be told then. Changed or not, it could end up with another user. */
	private static void checkNotAlsoAUserName(JdbcTemplate jdbc, UserIdColumn c, String ownRows, Object[] van) {
		List<Integer> unclear = jdbc.queryForList("SELECT DISTINCT m.OldID FROM " + c.qualifiedTable() + " t JOIN " + MAP
				+ " m ON " + c.holds("OldID") + " AND m.IsUserName = 1" + ownRows + " ORDER BY m.OldID", Integer.class,
				van);
		if (!unclear.isEmpty())
			throw new UserMasterRejectedException("User ID " + unclear.get(0) + " must change, but it is also a user name: "
					+ c.table() + "." + c.column() + " has records that can belong to either. Change that user name first");
	}

	/** As above; the temporary IDs are negative here, a high one would push up the next UserID MySQL hands out. */
	private void moveUsers(JdbcTemplate jdbc) {
		jdbc.update("UPDATE " + USERS + " u JOIN " + MAP + " m ON u.UserID = m.OldID SET u.UserID = -m.OldID");
		jdbc.update("UPDATE " + USERS + " u JOIN " + MAP + " m ON u.UserID = -m.OldID SET u.UserID = m.NewID");
	}

	private void writeCentralUsers(JdbcTemplate jdbc, List<String> columns, UserIdRemapPlan plan) {
		for (String column : UNIQUE_COLUMNS) {
			if (!has(columns, column))
				continue;
			// a value used by a user who stays is left out, else MySQL would write the central row over that user
			if (!plan.getKept().isEmpty())
				jdbc.update("UPDATE " + STAGING + " s JOIN " + USERS + " u ON u." + column + " = s." + column
						+ " AND u.UserID <> s.UserID SET s." + column + " = NULL WHERE u.UserID IN ("
						+ ids(plan.getKept()) + ")");
			// a value that central moved from one user to another must be free before it is written
			jdbc.update("UPDATE " + USERS + " u JOIN " + STAGING + " s ON s.UserID = u.UserID SET u." + column
					+ " = NULL WHERE NOT (u." + column + " <=> s." + column + ")");
		}
		String columnList = String.join(", ", columns);
		jdbc.update("INSERT INTO " + USERS + " (" + columnList + ") SELECT " + columnList + " FROM " + STAGING
				+ " ON DUPLICATE KEY UPDATE "
				+ columns.stream().map(c -> c + " = VALUES(" + c + ")").collect(Collectors.joining(", ")));
	}

	/**
	 * Without a date the next download of a table is a full one. Stored together with the new IDs, so it is not
	 * forgotten when the tables that store a user ID fail in this run; a saved table gets its date again.
	 */
	private void downloadMappingsInFull(JdbcTemplate jdbc) {
		Set<Integer> tables = new HashSet<>();
		jdbc.query("SELECT DownloadMasterTableID, TableName, VanColumnName FROM db_iemr.m_downloadmastertable", rs -> {
			if (storesUserId(rs.getString("TableName"), rs.getString("VanColumnName")))
				tables.add(rs.getInt("DownloadMasterTableID"));
		});
		if (!tables.isEmpty())
			jdbc.update("UPDATE db_iemr.m_downloadmastertable SET LastDownloadDate = NULL"
					+ " WHERE DownloadMasterTableID IN (" + ids(tables) + ")");
	}

	private List<UserIdColumn> findUserIdColumns(JdbcTemplate jdbc) {
		Set<String> foreignKeys = new HashSet<>(jdbc.queryForList(
				"SELECT LOWER(CONCAT(TABLE_SCHEMA, '.', TABLE_NAME, '.', COLUMN_NAME)) FROM information_schema.KEY_COLUMN_USAGE"
						+ " WHERE LOWER(REFERENCED_TABLE_SCHEMA) = 'db_iemr' AND LOWER(REFERENCED_TABLE_NAME) = 'm_user'"
						+ " AND LOWER(REFERENCED_COLUMN_NAME) = 'userid'",
				String.class));
		Set<String> uploadTables = new HashSet<>(jdbc.queryForList(
				"SELECT LOWER(CONCAT(TRIM(SchemaName), '.', TRIM(TableName))) FROM db_iemr.m_synctabledetail"
						+ " WHERE SchemaName IS NOT NULL AND TableName IS NOT NULL AND IFNULL(Deleted, b'0') = b'0'"
						+ " AND IFNULL(IsMaster, b'0') = b'0'",
				String.class));

		Map<String, List<Map<String, Object>>> tables = new LinkedHashMap<>();
		for (Map<String, Object> row : jdbc.queryForList("SELECT c.TABLE_SCHEMA AS s, c.TABLE_NAME AS t,"
				+ " c.COLUMN_NAME AS c, c.DATA_TYPE AS type, c.COLUMN_KEY AS k FROM information_schema.COLUMNS c"
				+ " JOIN information_schema.TABLES b ON b.TABLE_SCHEMA = c.TABLE_SCHEMA AND b.TABLE_NAME = c.TABLE_NAME"
				+ " WHERE c.TABLE_SCHEMA IN ('db_iemr', 'db_identity') AND b.TABLE_TYPE = 'BASE TABLE'"
				+ " ORDER BY c.TABLE_SCHEMA, c.TABLE_NAME, c.ORDINAL_POSITION"))
			tables.computeIfAbsent(row.get("s") + "." + row.get("t"), k -> new ArrayList<>()).add(row);

		List<UserIdColumn> found = new ArrayList<>();
		for (List<Map<String, Object>> tableColumns : tables.values()) {
			String schema = String.valueOf(tableColumns.get(0).get("s"));
			String table = String.valueOf(tableColumns.get(0).get("t"));
			String lowerTable = table.toLowerCase(Locale.ROOT);
			if (lowerTable.equals(USER_TABLE) || lowerTable.startsWith("t_user_id_remap")
					|| READ_ONLY_TABLES.contains(lowerTable))
				continue;
			List<String> key = new ArrayList<>();
			Set<String> names = new HashSet<>();
			for (Map<String, Object> column : tableColumns) {
				names.add(String.valueOf(column.get("c")).toLowerCase(Locale.ROOT));
				if ("PRI".equals(String.valueOf(column.get("k"))))
					key.add(String.valueOf(column.get("c")));
			}
			boolean uploaded = names.contains("processed")
					&& uploadTables.contains((schema + "." + table).toLowerCase(Locale.ROOT));
			for (Map<String, Object> column : tableColumns) {
				String name = String.valueOf(column.get("c"));
				String type = String.valueOf(column.get("type")).toLowerCase(Locale.ROOT);
				boolean foreignKey = foreignKeys.contains((schema + "." + table + "." + name).toLowerCase(Locale.ROOT));
				boolean text = (type.equals("varchar") || type.equals("char"))
						&& TEXT_USER_ID_COLUMNS.contains(lowerTable + "." + name.toLowerCase(Locale.ROOT));
				if (foreignKey || text
						|| ((type.equals("int") || type.equals("bigint")) && isUserIdColumn(table, name)))
					found.add(new UserIdColumn(schema, table, name, key, names.contains("vanid"), uploaded, text));
			}
		}
		return found;
	}

	private void createLogTables(JdbcTemplate jdbc) {
		jdbc.execute("CREATE TABLE IF NOT EXISTS " + REMAP_LOG + " (RemapID BIGINT AUTO_INCREMENT PRIMARY KEY,"
				+ " RunID VARCHAR(20) NOT NULL, VanID INT NULL, UserName VARCHAR(100) NULL, OldUserID INT NOT NULL,"
				+ " NewUserID INT NOT NULL, CreatedDate DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,"
				+ " KEY idx_user_id_remap_old (OldUserID), KEY idx_user_id_remap_new (NewUserID))");
		jdbc.execute("CREATE TABLE IF NOT EXISTS " + REMAP_ROW_LOG + " (RemapRowID BIGINT AUTO_INCREMENT PRIMARY KEY,"
				+ " RunID VARCHAR(20) NOT NULL, SchemaName VARCHAR(64) NOT NULL, TableName VARCHAR(64) NOT NULL,"
				+ " ColumnName VARCHAR(64) NOT NULL, RowKey VARCHAR(255) NULL, OldUserID INT NOT NULL,"
				+ " NewUserID INT NOT NULL, KEY idx_user_id_remap_row_run (RunID, TableName))");
	}

	private static String ids(Set<Integer> ids) {
		return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
	}

	private static int indexOf(List<String> columns, String name) {
		for (int n = 0; n < columns.size(); n++)
			if (columns.get(n).equalsIgnoreCase(name))
				return n;
		return -1;
	}

	private static boolean isBlank(Object value) {
		return value == null || String.valueOf(value).isBlank();
	}

	private static boolean has(List<String> columns, String name) {
		return columns.stream().anyMatch(name::equalsIgnoreCase);
	}
}
