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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * STOP-966 against a real AMRIT database. Skipped unless one is named:
 *
 * mvn test -Dmaven.test.skip=false -Dtest=UserMasterDownloadIT
 *     -Dsync.it.jdbcUrl=jdbc:mysql://127.0.0.1:3399/db_iemr -Dsync.it.user=root -Dsync.it.password=
 *
 * It writes and deletes users, so it runs only on a database without users: an empty MySQL with the AMRIT-DB
 * migrations applied.
 */
class UserMasterDownloadIT {

	private static final int VAN = 474;
	private static final String COLUMNS = "UserID,UserName,EmployeeID,ContactNo,CreatedBy";

	private final RemappedUserSessions sessions = mock(RemappedUserSessions.class);
	private final UserMasterDownloadService service = new UserMasterDownloadService();
	private JdbcTemplate jdbc;
	private boolean ours;

	@BeforeEach
	void setUp() {
		String url = System.getProperty("sync.it.jdbcUrl");
		assumeTrue(url != null && !url.isBlank(), "no database named with -Dsync.it.jdbcUrl");
		DriverManagerDataSource dataSource = new DriverManagerDataSource(url,
				System.getProperty("sync.it.user", "root"), System.getProperty("sync.it.password", ""));
		jdbc = new JdbcTemplate(dataSource);
		assumeTrue(number("SELECT COUNT(*) FROM m_user") == 0, "the database has users");
		ours = true;
		ReflectionTestUtils.setField(service, "dataSource", dataSource);
		ReflectionTestUtils.setField(service, "sessions", sessions);
		jdbc.update("INSERT INTO m_synctabledetail (SchemaName, TableName, CreatedBy) VALUES"
				+ " ('db_iemr', 'tb_screening', 'IT966')");
	}

	@AfterEach
	void tearDown() {
		if (!ours)
			return;
		for (String column : TEXT_COLUMNS)
			jdbc.update("DELETE FROM " + column.split("\\.")[0]);
		for (String table : List.of("cdtf_visit_details", "tb_screening", "m_userlangmapping", "m_usragentmapping", "m_userservicerolemapping",
				"t_inventory_alert_read", "m_user"))
			jdbc.update("DELETE FROM " + table);
		for (String table : List.of("m_synctabledetail", "m_downloadmastertable", "t_benvisitdetail", "m_role"))
			jdbc.update("DELETE FROM " + table + " WHERE CreatedBy = 'IT966'");
		jdbc.execute("TRUNCATE TABLE t_inventory_audit"); // refuses DELETE
		jdbc.execute("DROP TABLE IF EXISTS t_user_id_remap, t_user_id_remap_row");
		for (String backup : backups())
			jdbc.execute("DROP TABLE " + backup);
	}

	private int number(String sql, Object... args) {
		Integer value = jdbc.queryForObject(sql, Integer.class, args);
		return value == null ? -1 : value;
	}

	private List<String> backups() {
		return jdbc.queryForList("SELECT TABLE_NAME AS t FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'db_iemr'"
				+ " AND TABLE_NAME LIKE 'm\\_user\\_backup\\_%'", String.class);
	}

	private static Object[] row(int id, String name, String employeeId, String phone) {
		return new Object[] { String.valueOf(id), name, employeeId, phone, "central" };
	}

	private void localUser(int id, String name, String employeeId, String phone) {
		jdbc.update("INSERT INTO m_user (" + COLUMNS + ") VALUES (?, ?, ?, ?, 'laptop')", id, name, employeeId, phone);
	}

	private void screening(int id, int userId, Integer vanID, String processed) {
		jdbc.update("INSERT INTO tb_screening (id, user_id, vanID, vanSerialNo, processed) VALUES (?, ?, ?, ?, ?)", id,
				userId, vanID, id, processed);
	}

	private int screeningUser(int id) {
		return number("SELECT user_id FROM tb_screening WHERE id = ?", id);
	}

	private String processed(int id) {
		return jdbc.queryForObject("SELECT processed FROM tb_screening WHERE id = ?", String.class, id);
	}

	private String userName(int id) {
		List<String> names = jdbc.queryForList("SELECT UserName FROM m_user WHERE UserID = ?", String.class, id);
		return names.isEmpty() ? "<no user>" : names.get(0);
	}

	/** The ticket: 7 is GJ-474 on the laptop and somebody else on central, where GJ-474 is 5421. */
	@Test
	void recordsFollowTheirUserAndCentralsUsersAreSaved() throws Exception {
		localUser(7, "gj-474", "E474", null);
		localUser(9, "laptop-only", "E9", null);
		localUser(8, "c", "EC", null);
		localUser(5421, "b", "EB", null);
		localUser(20, "same", "E20", null);
		screening(1, 7, VAN, "P");
		screening(2, 8, VAN, "N");
		screening(3, 5421, null, "P");
		screening(4, 20, VAN, "P");
		screening(5, 7, 99, "P"); // of another van: 7 is central's user here
		jdbc.update("INSERT INTO m_userlangmapping (UserLangID, UserID, CreatedBy) VALUES (1, 7, 'x'), (2, 5421, 'x')");
		jdbc.update("INSERT INTO t_inventory_alert_read (AlertID, UserID) VALUES (1, 7), (1, 5421), (1, 8)");

		assertTrue(service.saveCentralUsers(COLUMNS, List.of(row(7, "someone", "E7", null),
				row(5421, "GJ-474", "E474", "9876543210"), row(8, "b", "EB", null), row(9000, "c", "EC", null), row(20, "same", "E20", "1"),
				row(30, "new", "E30", null)), VAN).userIdsChanged());

		assertEquals("someone", userName(7));
		assertEquals("GJ-474", userName(5421));
		assertEquals("b", userName(8));
		assertEquals("c", userName(9000));
		assertEquals("laptop-only", userName(9));
		assertEquals("new", userName(30));
		assertEquals(7, number("SELECT COUNT(*) FROM m_user"));

		assertEquals(5421, screeningUser(1));
		assertEquals(9000, screeningUser(2));
		assertEquals(8, screeningUser(3));
		assertEquals(20, screeningUser(4));
		assertEquals(7, screeningUser(5));
		assertEquals("N", processed(1), "uploaded before, goes up again");
		assertEquals("N", processed(3));
		assertEquals("P", processed(4), "not changed");
		assertEquals("P", processed(5), "not changed");
		assertEquals(5421, number("SELECT UserID FROM m_userlangmapping WHERE UserLangID = 1"));
		assertEquals(8, number("SELECT UserID FROM m_userlangmapping WHERE UserLangID = 2"));
		assertEquals(List.of(8, 5421, 9000),
				jdbc.queryForList("SELECT UserID FROM t_inventory_alert_read ORDER BY UserID", Integer.class));

		assertEquals(5421, number("SELECT NewUserID FROM t_user_id_remap WHERE OldUserID = 7"));
		assertEquals(3, number("SELECT COUNT(*) FROM t_user_id_remap"));
		assertEquals(3, number("SELECT COUNT(*) FROM t_user_id_remap_row WHERE TableName = 'tb_screening'"));
		assertEquals(1, backups().size());
		assertEquals(5, number("SELECT COUNT(*) FROM " + backups().get(0)));
		// before and after the change; 20 and 9 keep their ID and stay logged in
		verify(sessions, times(2)).end(argThat(names -> Set.copyOf(names).equals(Set.of("gj-474", "c", "b"))),
				argThat(ids -> Set.copyOf(ids).equals(Set.of(7, 8, 5421, 9000))));
	}

	@Test
	void aSecondDownloadChangesNothing() throws Exception {
		localUser(7, "gj-474", "E474", null);
		List<Object[]> central = List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null));
		assertTrue(service.saveCentralUsers(COLUMNS, central, VAN).userIdsChanged());
		screening(1, 5421, VAN, "P");

		assertFalse(service.saveCentralUsers(COLUMNS, central, VAN).userIdsChanged());

		assertEquals("P", processed(1));
		assertEquals(1, backups().size());
	}

	/** Not on central, ID free there: stays and is reported. Created on central afterwards: gets central's ID. */
	@Test
	void aUserNotOnCentralStaysUntilItIsCreatedThere() throws Exception {
		localUser(8, "laptop-only", "E8", "1");
		screening(1, 8, VAN, "P");

		UserMasterDownloadService.Result first = service.saveCentralUsers(COLUMNS,
				List.<Object[]>of(row(1, "x", "E1", null)), VAN);

		assertFalse(first.userIdsChanged());
		assertEquals(1, first.warnings().size());
		assertTrue(first.warnings().get(0).startsWith("laptop-only is not on central"), first.warnings().get(0));
		assertEquals("laptop-only", userName(8));
		assertEquals("x", userName(1));
		assertEquals("P", processed(1));
		verify(sessions, never()).end(any(), any());

		UserMasterDownloadService.Result second = service.saveCentralUsers(COLUMNS,
				List.of(row(1, "x", "E1", null), row(8, "y", "E9", null), row(6000, "laptop-only", "E8", null)), VAN);

		assertTrue(second.userIdsChanged());
		assertTrue(second.warnings().isEmpty());
		assertEquals("laptop-only", userName(6000));
		assertEquals("y", userName(8));
		assertEquals(6000, screeningUser(1));
		assertEquals("N", processed(1));
	}

	@Test
	void aUserNotOnCentralWhoseIdIsUsedThereStopsTheDownload() {
		localUser(7, "laptop-only", "E1", null);
		localUser(9, "gj-474", "E474", null);

		Exception e = assertThrows(UserMasterRejectedException.class, () -> service.saveCentralUsers(COLUMNS,
				List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)), VAN));

		assertTrue(e.getMessage().startsWith("laptop-only is not on central, and its user ID 7 belongs to someone"),
				e.getMessage());
		assertEquals("laptop-only", userName(7));
		assertEquals("gj-474", userName(9));
		assertEquals(2, number("SELECT COUNT(*) FROM m_user"));
		verify(sessions, never()).end(any(), any());
	}

	@Test
	void anotherEmployeeIdStopsTheDownloadBeforeAnythingIsChanged() {
		localUser(7, "gj-474", "E1", "9999999999");
		localUser(8, "laptop-only", "E8", null);
		screening(1, 7, VAN, "P");

		Exception e = assertThrows(UserMasterRejectedException.class, () -> service.saveCentralUsers(COLUMNS,
				List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E2", "9999999999")), VAN));

		assertEquals("gj-474: employee ID is E1 on this laptop, E2 on central", e.getMessage());
		assertEquals("gj-474", userName(7));
		assertEquals("laptop-only", userName(8));
		assertEquals(2, number("SELECT COUNT(*) FROM m_user"));
		assertEquals("P", processed(1));
		assertTrue(backups().isEmpty());
	}

	@Test
	void theDummyPhoneOfAnotherUserDoesNotMatter() throws Exception {
		localUser(7, "a", "E1", "9999999999");

		assertTrue(service.saveCentralUsers(COLUMNS,
				List.of(row(7, "someone", "E7", "9999999999"), row(8, "a", "E1", "1")), VAN).userIdsChanged());

		assertEquals("someone", userName(7));
		assertEquals("a", userName(8));
	}

	@Test
	void theRoleMappingKeepsItsRowAndVillages() throws Exception {
		localUser(7, "gj-474", "E474", null);
		jdbc.update("INSERT INTO m_userservicerolemapping (USRMappingID, UserID, Villageid, VanID, CreatedBy)"
				+ " VALUES (70, 7, '11,12', ?, 'IT966')", VAN);

		service.saveCentralUsers(COLUMNS, List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)),
				VAN);

		assertEquals(1, number("SELECT COUNT(*) FROM m_userservicerolemapping"));
		assertEquals(5421, number("SELECT UserID FROM m_userservicerolemapping WHERE USRMappingID = 70"
				+ " AND Villageid = '11,12' AND VanID = ?", VAN));
	}

	@Test
	void usersWithAReservedIdDoNotMakeTheListIncomplete() throws Exception {
		List<Object[]> central = new ArrayList<>();
		for (int n = 1; n <= 9; n++) {
			localUser(n, "u" + n, "E" + n, null);
			central.add(row(n, "u" + n, "E" + n, null));
		}
		localUser(100_474_001, "x", null, null);
		localUser(100_474_002, "y", null, null);

		assertEquals(2, service.saveCentralUsers(COLUMNS, central, VAN).warnings().size());
	}

	@Test
	void withoutTheLogoutNoUserIsChanged() {
		localUser(7, "gj-474", "E474", null);
		screening(1, 7, VAN, "P");
		doThrow(new IllegalStateException("Redis is down")).when(sessions).end(any(), any());

		Exception e = assertThrows(UserMasterRejectedException.class, () -> service.saveCentralUsers(COLUMNS,
				List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)), VAN));

		assertTrue(e.getMessage().contains("Check that Redis is running"), e.getMessage());
		assertEquals("gj-474", userName(7));
		assertEquals(7, screeningUser(1));
		assertTrue(backups().isEmpty());
	}

	@Test
	void aFailedSecondLogoutIsAWarning() throws Exception {
		localUser(7, "gj-474", "E474", null);
		doNothing().doThrow(new IllegalStateException("Redis is down")).when(sessions).end(any(), any());

		assertEquals(List.of("Log these users out, their user ID was changed: gj-474"), service.saveCentralUsers(COLUMNS,
				List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)), VAN).warnings());

		assertEquals("gj-474", userName(5421));
	}

	@Test
	void anIncompleteListChangesNothing() {
		for (int n = 1; n <= 10; n++)
			localUser(n, "u" + n, "E" + n, null);
		List<Object[]> eight = new ArrayList<>();
		for (int n = 1; n <= 8; n++)
			eight.add(row(n, "u" + n, "E" + n, null));

		assertThrows(UserMasterRejectedException.class, () -> service.saveCentralUsers(COLUMNS, eight, VAN));
		assertThrows(UserMasterRejectedException.class,
				() -> service.saveCentralUsers(COLUMNS, List.<Object[]>of(row(1, " ", "E1", null)), VAN));

		assertEquals("u10", userName(10));
		assertEquals(10, number("SELECT COUNT(*) FROM m_user"));
	}

	/** The audit log refuses updates; that must not undo the change of all other tables. */
	@Test
	void theReadOnlyAuditLogDoesNotStopTheChange() throws Exception {
		localUser(7, "gj-474", "E474", null);
		screening(1, 7, VAN, "P");
		jdbc.update("INSERT INTO t_inventory_audit (EntityType, Action, UserID, CreatedBy) VALUES ('x', 'x', 7, 'gj-474')");

		assertTrue(service.saveCentralUsers(COLUMNS,
				List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)), VAN).userIdsChanged());

		assertEquals(5421, screeningUser(1));
		assertEquals(7, number("SELECT UserID FROM t_inventory_audit"));
		assertEquals(5421, number("SELECT NewUserID FROM t_user_id_remap WHERE OldUserID = 7"));
	}

	@Test
	void theDoctorOfAVisitGetsTheNewId() throws Exception {
		localUser(7, "gj-474", "E474", null);
		jdbc.update("INSERT INTO t_benvisitdetail (DoctorID, VanID, CreatedBy) VALUES (7, ?, 'IT966')", VAN);

		service.saveCentralUsers(COLUMNS, List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)),
				VAN);

		assertEquals(5421, number("SELECT DoctorID FROM t_benvisitdetail WHERE CreatedBy = 'IT966'"));
	}

	private static final List<String> TEXT_COLUMNS = List.of("tb_screening.created_by", "tb_suspected.created_by",
			"t_benvisitdetail.CreatedBy", "tb_confirmed_cases.created_by", "tb_confirmed_cases.modified_by",
			"tb_referral_follow_up.created_by", "tb_referral_follow_up.updated_by", "tb_referral_follow_up.synced_by",
			"tb_tpt_follow_up.created_by", "tb_tpt_follow_up.updated_by", "tb_diagnostic_order.created_by",
			"tb_diagnostic_order.modified_by", "tb_diagnostic_order.manually_entered_by",
			"tb_diagnostic_result.created_by", "tb_diagnostic_result.modified_by", "malaria_follow_up.modified_by",
			"general_checkup_followup.created_by", "asha_profile.employee_id");

	/** One row per value; columns without a default are filled by MySQL, as the values do not matter here. */
	private void rowsWith(String tableAndColumn, String... values) {
		String[] c = tableAndColumn.split("\\.");
		jdbc.execute((java.sql.Connection connection) -> {
			try (java.sql.Statement st = connection.createStatement()) {
				st.execute("SET SESSION sql_mode = '', foreign_key_checks = 0");
				String more = switch (c[0]) {
				case "tb_diagnostic_result" -> "external_order_id";
				case "asha_profile" -> "mobile_number";
				default -> null;
				};
				for (int n = 0; n < values.length; n++)
					st.execute("INSERT INTO " + c[0] + " (" + c[1] + (more == null ? "" : ", " + more) + ") VALUES ('"
							+ values[n] + "'" + (more == null ? "" : ", '987654321" + n + "'") + ")");
			}
			return null;
		});
	}

	/** In the order in which the rows were added. */
	private List<String> values(String tableAndColumn) {
		String[] c = tableAndColumn.split("\\.");
		String key = jdbc.queryForObject("SELECT COLUMN_NAME AS k FROM information_schema.COLUMNS WHERE TABLE_SCHEMA ="
				+ " 'db_iemr' AND TABLE_NAME = ? AND EXTRA LIKE '%auto_increment%'", String.class, c[0]);
		return jdbc.queryForList("SELECT " + c[1] + " FROM " + c[0] + " ORDER BY " + key, String.class);
	}

	/** 7 and 8 swap, so a wrong order of the updates would mix them up. Everything that is not exactly an ID stays. */
	@Test
	void aUserIdStoredAsTextIsChangedAndEverythingElseStays() throws Exception {
		List<Object[]> central = List.of(row(8, "gj-474", "E474", null), row(7, "b", "EB", null));
		for (String column : TEXT_COLUMNS) {
			jdbc.update("DELETE FROM m_user");
			jdbc.update("DELETE FROM " + column.split("\\.")[0]);
			localUser(7, "gj-474", "E474", null);
			localUser(8, "b", "EB", null);
			rowsWith(column, "7", "8", "gj-474", "7a", "07", "77", "SYSTEM");

			assertTrue(service.saveCentralUsers(COLUMNS, central, VAN).userIdsChanged());

			assertEquals(List.of("8", "7", "gj-474", "7a", "07", "77", "SYSTEM"), values(column), column);
			String[] c = column.split("\\.");
			assertEquals(1, number("SELECT COUNT(*) FROM t_user_id_remap_row WHERE TableName = ? AND ColumnName = ?"
					+ " AND OldUserID = 7 AND NewUserID = 8", c[0], c[1]), column);
		}
	}

	@Test
	void theCreatorOfAScreeningFollowsItsUserAndOnlyChangedRowsGoUpAgain() throws Exception {
		localUser(7, "gj-474", "E474", null);
		screening(1, 7, VAN, "P");
		screening(2, 20, VAN, "P");
		screening(3, 20, 99, "P"); // of another van
		jdbc.update("UPDATE tb_screening SET created_by = '7' WHERE id IN (1, 3)");
		jdbc.update("UPDATE tb_screening SET created_by = 'gj-474' WHERE id = 2");
		jdbc.update("UPDATE tb_screening SET processed = 'P'");

		service.saveCentralUsers(COLUMNS, List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)),
				VAN);

		assertEquals(List.of("5421", "gj-474", "7"),
				jdbc.queryForList("SELECT created_by FROM tb_screening ORDER BY id", String.class));
		assertEquals(List.of("N", "P", "P"),
				jdbc.queryForList("SELECT processed FROM tb_screening ORDER BY id", String.class));
	}

	/** 7 and 8 swap and a third user is named 7: whose record created by "7" is cannot be told. */
	@Test
	void anOldIdThatIsAlsoAUserNameStopsTheDownload() {
		localUser(7, "alice", "E1", null);
		localUser(8, "bob", "E2", null);
		localUser(20, "7", "E20", null);
		screening(1, 7, VAN, "P");
		jdbc.update("UPDATE tb_screening SET created_by = '7', processed = 'P'");

		Exception e = assertThrows(UserMasterRejectedException.class, () -> service.saveCentralUsers(COLUMNS,
				List.of(row(8, "alice", "E1", null), row(7, "bob", "E2", null), row(20, "7", "E20", null)), VAN));

		assertTrue(e.getMessage().startsWith("User ID 7 must change, but it is also a user name: tb_screening.created_by"),
				e.getMessage());
		assertEquals("alice", userName(7));
		assertEquals("bob", userName(8));
		assertEquals(7, screeningUser(1));
		assertEquals("P", processed(1));
		assertEquals(0, number("SELECT COUNT(*) FROM t_user_id_remap"));
		assertTrue(backups().isEmpty());
	}

	@Test
	void anOldIdThatIsAlsoAUserNameIsFineWithoutSuchRecords() throws Exception {
		localUser(7, "alice", "E1", null);
		localUser(20, "7", "E20", null);
		screening(1, 7, VAN, "P");
		jdbc.update("UPDATE tb_screening SET created_by = 'alice'");

		assertTrue(service.saveCentralUsers(COLUMNS,
				List.of(row(5421, "alice", "E1", null), row(20, "7", "E20", null)), VAN).userIdsChanged());

		assertEquals(5421, screeningUser(1));
		assertEquals(List.of("alice"), values("tb_screening.created_by"));
	}

	@Test
	void nurseLabTechnicianAndUpdatedByGetTheNewId() throws Exception {
		localUser(7, "gj-474", "E474", null);
		jdbc.update("INSERT INTO t_benvisitdetail (NurseID, LabTechnicianID, VanID, CreatedBy) VALUES (7, 7, ?, 'IT966')",
				VAN);
		rowsWith("cdtf_visit_details.updated_by", "7");

		service.saveCentralUsers(COLUMNS, List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)),
				VAN);

		assertEquals(1, number("SELECT COUNT(*) FROM t_benvisitdetail WHERE CreatedBy = 'IT966' AND NurseID = 5421"
				+ " AND LabTechnicianID = 5421"));
		assertEquals(List.of("5421"), values("cdtf_visit_details.updated_by"));
	}

	@Test
	void onlyAfterAChangeAreTheTablesWithUserIdsDownloadedInFullNextTime() throws Exception {
		localUser(7, "gj-474", "E474", null);
		jdbc.update("INSERT INTO m_downloadmastertable (TableName, VanColumnName, LastDownloadDate, CreatedBy) VALUES"
				+ " ('m_userlangmapping', 'UserLangID,UserID', NOW(), 'IT966'), ('m_village', 'VillageID', NOW(), 'IT966')");
		String full = "SELECT COUNT(*) FROM m_downloadmastertable WHERE CreatedBy = 'IT966' AND LastDownloadDate IS NULL";

		service.saveCentralUsers(COLUMNS, List.<Object[]>of(row(7, "gj-474", "E474", null)), VAN);
		assertEquals(0, number(full));

		service.saveCentralUsers(COLUMNS, List.of(row(7, "someone", "E7", null), row(5421, "gj-474", "E474", null)),
				VAN);
		assertEquals(1, number(full + " AND TableName = 'm_userlangmapping'"));
		assertEquals(1, number(full));
	}

	private static final String ROLE_COLUMNS = "USRMappingID,UserID,RoleID,ProviderServiceMapID,Villageid,VillageName,"
			+ "Deleted,CreatedBy,CreatedDate";
	private static final String LAPTOP = "2024-05-05 10:00:00";
	private static final String CENTRAL = "2023-01-01 09:00:00";

	/** Roles and service lines do not exist in the test database. */
	private void withoutForeignKeys(String sql, Object... values) {
		jdbc.execute((java.sql.Connection connection) -> {
			try (java.sql.Statement st = connection.createStatement();
					java.sql.PreparedStatement ps = connection.prepareStatement(sql)) {
				st.execute("SET SESSION foreign_key_checks = 0");
				for (int n = 0; n < values.length; n++)
					ps.setObject(n + 1, values[n]);
				ps.executeUpdate();
			}
			return null;
		});
	}

	private static final String SAVE_ROLE = "INSERT INTO m_userservicerolemapping (" + ROLE_COLUMNS
			+ ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

	private void role(int id, int userId, int roleId, String villages, String created) {
		withoutForeignKeys(SAVE_ROLE, id, userId, roleId, null, villages, villages == null ? null : "v" + villages, false,
				"x", created);
	}

	private static Object[] centralRole(int id, int userId, int roleId, String villages) {
		return new Object[] { String.valueOf(id), String.valueOf(userId), String.valueOf(roleId), null, villages,
				villages == null ? null : "c" + villages, false, "central", CENTRAL };
	}

	/** With the users and roles they refer to, as role mappings are saved with the foreign keys on. */
	private void saveRoles(Object[]... rows) throws Exception {
		for (int role : List.of(224, 225))
			withoutForeignKeys("INSERT IGNORE INTO m_role (RoleID, RoleName, CreatedBy) VALUES (?, 'IT966', 'IT966')", role);
		for (int user : List.of(1, 2, 8, 9, 5421))
			jdbc.update("INSERT IGNORE INTO m_user (UserID, UserName, CreatedBy) VALUES (?, ?, 'IT966')", user, "u" + user);
		// as DownloadDataFromServerImpl builds it
		service.saveRoleMappings(ROLE_COLUMNS, List.of(rows), SAVE_ROLE + " ON DUPLICATE KEY UPDATE "
				+ java.util.Arrays.stream(ROLE_COLUMNS.split(",")).map(c -> c + "=VALUES(" + c + ")")
						.collect(java.util.stream.Collectors.joining(",")));
	}

	/** Active roles as ID:user:role:villages. */
	private List<String> roles() {
		return jdbc.queryForList("SELECT CONCAT_WS(':', USRMappingID, UserID, RoleID, IFNULL(Villageid, '-')) FROM"
				+ " m_userservicerolemapping WHERE Deleted = b'0' ORDER BY USRMappingID", String.class);
	}

	/** Central has the role of the laptop with another ID and without villages: one row, with the villages. */
	@Test
	void aRoleThatCentralHasTooStaysOneRowWithItsVillages() throws Exception {
		role(70, 5421, 225, "11,12", LAPTOP);
		jdbc.update("INSERT INTO m_usragentmapping (USRMappingID, CreatedBy) VALUES (70, 'IT966')");

		saveRoles(centralRole(900, 5421, 225, null));

		assertEquals(List.of("900:5421:225:11,12"), roles());
		assertEquals(1, number("SELECT COUNT(*) FROM m_userservicerolemapping"));
		assertEquals("v11,12", jdbc.queryForObject("SELECT VillageName FROM m_userservicerolemapping", String.class));
		assertEquals(900, number("SELECT USRMappingID FROM m_usragentmapping WHERE CreatedBy = 'IT966'"));

		saveRoles(centralRole(900, 5421, 225, ""));
		assertEquals(List.of("900:5421:225:11,12"), roles(), "the next download keeps them too");
	}

	@Test
	void centralsVillagesReplaceThoseOfTheLaptop() throws Exception {
		role(70, 5421, 225, "11,12", LAPTOP);

		saveRoles(centralRole(900, 5421, 225, "13"));

		assertEquals(List.of("900:5421:225:13"), roles());
	}

	/** The save fails after the rows were joined: the villages must still be there for the next download. */
	@Test
	void aFailedSaveOfTheRolesLosesNoVillages() throws Exception {
		role(70, 5421, 225, "11,12", LAPTOP);
		role(900, 5421, 225, null, CENTRAL);

		// role 999 does not exist
		assertThrows(Exception.class,
				() -> saveRoles(centralRole(900, 5421, 225, null), centralRole(901, 5421, 999, null)));

		assertEquals(List.of("70:5421:225:11,12", "900:5421:225:-"), roles());

		saveRoles(centralRole(900, 5421, 225, null));
		assertEquals(List.of("900:5421:225:11,12"), roles());
	}

	/** Two rows from a download before this fix. */
	@Test
	void anExistingDoubleRoleIsJoined() throws Exception {
		role(70, 5421, 225, "11,12", LAPTOP);
		role(900, 5421, 225, null, CENTRAL);

		saveRoles(centralRole(900, 5421, 225, null));

		assertEquals(List.of("900:5421:225:11,12"), roles());
		assertEquals(1, number("SELECT COUNT(*) FROM m_userservicerolemapping WHERE USRMappingID = 70 AND Deleted = b'1'"));
	}

	@Test
	void aRoleTheLaptopHasTwiceLosesNoVillages() throws Exception {
		role(70, 5421, 225, "11,12", LAPTOP);
		role(71, 5421, 225, "13", LAPTOP);
		role(72, 5421, 225, "12", LAPTOP);

		saveRoles(centralRole(900, 5421, 225, null));

		assertEquals(List.of("71:5421:225:13", "900:5421:225:11,12"), roles());
	}

	@Test
	void otherRolesAndUsersAreNotJoined() throws Exception {
		role(70, 5421, 224, "1", LAPTOP); // another role
		role(71, 8, 225, "2", LAPTOP); // another user
		Object[] deleted = centralRole(901, 8, 225, null);
		deleted[6] = true; // deleted on central: does not take over the role of the laptop

		saveRoles(centralRole(900, 5421, 225, null), deleted);

		assertEquals(List.of("70:5421:224:1", "71:8:225:2", "900:5421:225:-"), roles());
	}

	/** 70 is alice's role here and bob's on central, where alice's role is 90. */
	@Test
	void aRoleIdThatBelongsToAnotherUserOnCentralReplacesNothing() throws Exception {
		role(70, 1, 225, "11,12", LAPTOP);

		saveRoles(centralRole(70, 2, 225, "90"), centralRole(90, 1, 225, null));

		assertEquals(List.of("70:2:225:90", "90:1:225:11,12"), roles());
	}

	@Test
	void aRoleOfTheLaptopOnlyMakesRoomForCentrals() throws Exception {
		role(70, 1, 225, "11,12", LAPTOP);
		role(71, 5421, 224, "5", LAPTOP); // same user, but another role than central's 71
		jdbc.update("INSERT INTO m_usragentmapping (USRMappingID, CreatedBy) VALUES (70, 'IT966')");

		for (int n = 0; n < 2; n++) {
			saveRoles(centralRole(70, 2, 225, "90"), centralRole(71, 5421, 225, "6"));

			assertEquals(List.of("70:2:225:90", "71:5421:225:6", "100000001:1:225:11,12", "100000002:5421:224:5"),
					roles(), "download " + n);
			assertEquals(100_000_001, number("SELECT USRMappingID FROM m_usragentmapping WHERE CreatedBy = 'IT966'"));
		}
	}

	@Test
	void centralsOwnRoleIsUpdatedAsBefore() throws Exception {
		role(70, 8, 225, "1", CENTRAL);

		saveRoles(centralRole(70, 9, 225, null)); // central gave the row to another user: not with the old villages

		assertEquals(List.of("70:9:225:-"), roles());
	}

	/** Central gave its row 900 to alice, who has that role on the laptop with another ID. */
	@Test
	void anIdUsedByAUserWhoIsNotInCentralsListIsNotFree() throws Exception {
		role(70, 1, 225, "11,12", LAPTOP);
		role(900, 8, 225, "5", CENTRAL);

		saveRoles(centralRole(900, 1, 225, null));

		assertEquals(List.of("900:1:225:11,12"), roles());
	}

	@Test
	void roleMappingsWithoutANeededColumnAreRejected() {
		role(70, 8, 225, "1", LAPTOP);

		String columns = "USRMappingID,UserID,RoleID,ProviderServiceMapID,CreatedDate,Villageid";
		for (String missing : columns.split(",")) {
			String others = java.util.Arrays.stream(columns.split(",")).filter(c -> !c.equals(missing))
					.collect(java.util.stream.Collectors.joining(","));
			Exception e = assertThrows(UserMasterRejectedException.class,
					() -> service.saveRoleMappings(others, List.<Object[]>of(new Object[5]), "unused"));
			assertEquals("The role mappings must be downloaded with " + missing, e.getMessage());
		}
		assertEquals(List.of("70:8:225:1"), roles());
	}

	/** Same user on both sides: central's values replace the laptop's, with another ID as well as with the same. */
	@Test
	void changedFieldsAreTakenFromCentral() throws Exception {
		localUser(7, "a", "E1", "1111111111");
		localUser(20, "b", "E2", "2222222222");

		service.saveCentralUsers(COLUMNS,
				List.of(row(5421, "a", "E1", "3333333333"), row(20, "b", "E2", "4444444444")), VAN);

		assertEquals(1, number("SELECT COUNT(*) FROM m_user WHERE UserID = 5421 AND ContactNo = '3333333333'"));
		assertEquals(1, number("SELECT COUNT(*) FROM m_user WHERE UserID = 20 AND ContactNo = '4444444444'"));
		assertEquals(2, number("SELECT COUNT(*) FROM m_user"));
	}

	@Test
	void aUserRenamedOnCentralGetsTheNewName() throws Exception {
		localUser(20, "old-name", "E20", null);

		assertTrue(service.saveCentralUsers(COLUMNS, List.<Object[]>of(row(20, "new-name", "E20", null)), VAN).warnings()
				.isEmpty());

		assertEquals("new-name", userName(20));
	}

	/** Renamed on central and with another ID there: nothing tells that it is the same user. */
	@Test
	void anEmployeeIdUsedByALaptopOnlyUserIsLeftOutOfCentralsUser() throws Exception {
		localUser(7, "old-name", "E1", null);

		service.saveCentralUsers(COLUMNS, List.<Object[]>of(row(5421, "new-name", "E1", null)), VAN);

		assertEquals("old-name", userName(7));
		assertEquals("new-name", userName(5421));
		assertEquals(1, number("SELECT COUNT(*) FROM m_user WHERE UserID = 5421 AND EmployeeID IS NULL"));
	}

	@Test
	void valuesCentralMovedBetweenUsersAreSaved() throws Exception {
		localUser(1, "a", "E1", null);
		localUser(2, "b", "E2", null);

		// created at the same time: the same users, central only corrected their employee IDs
		String created = "2024-01-01 10:00:00";
		jdbc.update("UPDATE m_user SET CreatedDate = ?", created);

		service.saveCentralUsers(COLUMNS + ",CreatedDate",
				List.of(new Object[] { "1", "a", "E2", null, "central", created },
						new Object[] { "2", "b", "E1", null, "central", created }),
				VAN);

		assertEquals(1, number("SELECT UserID FROM m_user WHERE EmployeeID = 'E2'"));
		assertEquals(2, number("SELECT UserID FROM m_user WHERE EmployeeID = 'E1'"));
	}

	@Test
	void aFailureAtTheEndPutsEverythingBack() {
		localUser(7, "gj-474", "E474", null);
		screening(1, 7, VAN, "P");
		// Status 32000 does not exist: the foreign key rejects the last statement, after all IDs were changed
		assertThrows(Exception.class, () -> service.saveCentralUsers(COLUMNS + ",StatusID",
				List.of(new Object[] { "7", "someone", "E7", null, "c", null },
						new Object[] { "5421", "gj-474", "E474", null, "c", "32000" }),
				VAN));

		assertEquals("gj-474", userName(7));
		assertEquals(1, number("SELECT COUNT(*) FROM m_user"));
		assertEquals(7, screeningUser(1));
		assertEquals("P", processed(1));
		assertEquals(0, number("SELECT COUNT(*) FROM t_user_id_remap"));
		assertEquals(0, number("SELECT COUNT(*) FROM t_user_id_remap_row"));
		assertTrue(backups().isEmpty());
	}

	@Test
	void anEmptyAnswerChangesNothing() {
		localUser(7, "gj-474", "E474", null);

		assertThrows(UserMasterRejectedException.class, () -> service.saveCentralUsers(COLUMNS, List.of(), VAN));

		assertEquals("gj-474", userName(7));
	}
}
