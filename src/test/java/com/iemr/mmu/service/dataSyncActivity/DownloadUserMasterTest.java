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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncDownloadMaster;
import com.iemr.mmu.repo.syncActivity_syncLayer.SyncDownloadMasterRepo;
import com.iemr.mmu.service.dataSyncActivity.UserMasterDownloadService.Result;
import com.sun.net.httpserver.HttpServer;

/** STOP-966: how the masters download treats m_user and the tables that store a user ID. */
class DownloadUserMasterTest {

	private final SyncDownloadMasterRepo repo = mock(SyncDownloadMasterRepo.class);
	private final DataSyncRepository dataSyncRepository = mock(DataSyncRepository.class);
	private final UserMasterDownloadService users = mock(UserMasterDownloadService.class);
	private final DownloadDataFromServerImpl service = new DownloadDataFromServerImpl();
	private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
	private HttpServer central;
	private volatile boolean slow;

	@BeforeEach
	void setUp() throws Exception {
		central = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		central.createContext("/", exchange -> {
			requests.add(JsonParser.parseString(
					new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject());
			if (slow)
				try {
					Thread.sleep(150);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			byte[] body = "{\"statusCode\":200,\"data\":[{\"UserID\":5421,\"UserName\":\"gj-474\"}]}"
					.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		central.start();
		ReflectionTestUtils.setField(service, "dataSyncDownloadUrl",
				"http://127.0.0.1:" + central.getAddress().getPort() + "/");
		ReflectionTestUtils.setField(service, "stopTBLaptop", true);
		ReflectionTestUtils.setField(service, "syncDownloadMasterRepo", repo);
		ReflectionTestUtils.setField(service, "dataSyncRepository", dataSyncRepository);
		ReflectionTestUtils.setField(service, "userMasterDownloadService", users);
		when(users.saveCentralUsers(anyString(), anyList(), any())).thenReturn(new Result(false, List.of()));
		ReflectionTestUtils.setField(DownloadDataFromServerImpl.class, "progressCounter", 0);
		ReflectionTestUtils.setField(DownloadDataFromServerImpl.class, "totalCounter", 0);
		when(repo.updateTableSyncDownloadMasterForLastDownloadDate(anyInt())).thenReturn(1);
		when(dataSyncRepository.updateLatestMasterInLocal(anyString(), anyList())).thenReturn(new int[] { 1 });
	}

	@AfterEach
	void tearDown() {
		central.stop(0);
	}

	private static SyncDownloadMaster table(int id, String name, String columns) {
		SyncDownloadMaster table = new SyncDownloadMaster();
		table.setDownloadMasterTableID(id);
		table.setSchemaName("db_iemr");
		table.setTableName(name);
		table.setVanColumnName(columns);
		table.setMasterType("A");
		table.setLastDownloadDate(Timestamp.valueOf("2026-01-01 00:00:00"));
		return table;
	}

	private static ArrayList<SyncDownloadMaster> tables() {
		return new ArrayList<>(List.of(table(1, "m_gender", "GenderID,GenderName"),
				table(2, "m_UserLangMapping", "UserLangID,UserID"), table(3, "m_User", "UserID,UserName"),
				table(4, "m_village", "VillageID,VillageName")));
	}

	private void download() throws Exception {
		download(tables());
	}

	private void download(ArrayList<SyncDownloadMaster> tables) throws Exception {
		when(repo.getDownloadTables()).thenReturn(tables);
		service.downloadMasterDataFromServer("key", null, 474, 1);
		long deadline = System.currentTimeMillis() + 20_000;
		while (counter("progressCounter") < 4 && System.currentTimeMillis() < deadline)
			Thread.sleep(20);
		assertEquals(4, counter("progressCounter"));
	}

	private static int counter(String name) {
		return (int) ReflectionTestUtils.getField(DownloadDataFromServerImpl.class, name);
	}

	private List<String> requestedTables() {
		return requests.stream().map(r -> r.get("tableName").getAsString()).toList();
	}

	/** Whether the request asks only for rows changed since the last download. */
	private boolean incremental(int request) {
		return requests.get(request).has("lastDownloadDate")
				&& !requests.get(request).get("lastDownloadDate").isJsonNull();
	}

	@Test
	void usersAreAskedForOnceInFullAndBeforeTheirMappings() throws Exception {
		when(users.saveCentralUsers(anyString(), anyList(), any())).thenReturn(new Result(true, List.of()));

		download();

		assertEquals(List.of("m_gender", "m_User", "m_UserLangMapping", "m_village"), requestedTables());
		assertFalse(incremental(1), "all users");
		assertFalse(incremental(2), "mappings in full, user IDs changed");
		assertTrue(incremental(3), "other masters stay incremental");
		verify(users, times(1)).saveCentralUsers(eq("UserID,UserName"), anyList(), eq(474));
		verify(dataSyncRepository, times(3)).updateLatestMasterInLocal(anyString(), anyList());
		assertEquals(0, counter("failedCounter"));
	}

	@Test
	void mappingsStayIncrementalWhenNoUserIdChanged() throws Exception {
		download();

		assertTrue(incremental(2));
	}

	@Test
	void withoutTheUsersTheirMappingsAreNotDownloaded() throws Exception {
		when(users.saveCentralUsers(anyString(), anyList(), any())).thenThrow(new IllegalStateException("rolled back"));

		download();

		assertEquals(List.of("m_gender", "m_User", "m_village"), requestedTables());
		assertEquals("m_User | m_UserLangMapping | ", String.valueOf(service.getDownloadStatus().get("failedMasters")));
		verify(repo, never()).updateTableSyncDownloadMasterForLastDownloadDate(3);
	}

	@Test
	void theReasonOfARejectedUserMasterIsShownUntilTheNextDownload() throws Exception {
		String reason = "gj-474: employee ID is E1 on this laptop, E2 on central";
		when(users.saveCentralUsers(anyString(), anyList(), any())).thenThrow(new UserMasterRejectedException(reason))
				.thenReturn(new Result(false, List.of("x is not on central")));

		download();
		assertEquals(Map.of("m_User", reason), service.getDownloadStatus().get("failedReasons"));

		assertEquals(List.of(), service.getDownloadStatus().get("warnings"));

		download();
		assertEquals(Map.of(), service.getDownloadStatus().get("failedReasons"));
		assertEquals(List.of("x is not on central"), service.getDownloadStatus().get("warnings"));
		assertEquals(0, counter("failedCounter"), "a warning is no failure");
	}

	@Test
	void technicalErrorsAreNotShownAsReason() throws Exception {
		when(users.saveCentralUsers(anyString(), anyList(), any())).thenThrow(new IllegalStateException("SQL"));

		download();

		assertEquals(Map.of(), service.getDownloadStatus().get("failedReasons"));
	}

	@Test
	void aUserMasterThatIsNotForAllUsersIsRejected() throws Exception {
		ArrayList<SyncDownloadMaster> tables = tables();
		tables.get(2).setMasterType("V");

		download(tables);

		assertTrue(String.valueOf(service.getDownloadStatus().get("failedReasons")).contains("MasterType A"));
		verify(users, never()).saveCentralUsers(anyString(), anyList(), any());
	}

	@Test
	void roleMappingsAreSavedByTheirOwnMethod() throws Exception {
		ArrayList<SyncDownloadMaster> tables = tables();
		tables.get(1).setTableName("m_UserServiceRoleMapping");
		when(users.saveRoleMappings(anyString(), anyList(), anyString())).thenReturn(new int[] { 1 });

		download(tables);

		verify(users).saveRoleMappings(eq("UserLangID,UserID"), anyList(), contains("m_UserServiceRoleMapping"));
		verify(dataSyncRepository, never()).updateLatestMasterInLocal(contains("m_UserServiceRoleMapping"), anyList());
		assertFalse(incremental(2), "all roles, also when no user ID changed");
		assertEquals(0, counter("failedCounter"));
	}

	@Test
	void ofTwoStartsAtTheSameTimeOnlyOneRuns() throws Exception {
		slow = true;
		CountDownLatch bothStarted = new CountDownLatch(2);
		when(repo.getDownloadTables()).thenAnswer(call -> {
			Thread.sleep(300); // time for the second start to pass the check
			return tables();
		});
		List<String> answers = new CopyOnWriteArrayList<>();
		List<Thread> starts = new ArrayList<>();
		for (int n = 0; n < 2; n++) {
			Thread start = new Thread(() -> {
				bothStarted.countDown();
				try {
					bothStarted.await();
					answers.add(service.downloadMasterDataFromServer("key", null, 474, 1));
				} catch (Exception e) {
					answers.add(e.toString());
				}
			});
			starts.add(start);
			start.start();
		}
		for (Thread start : starts)
			start.join();
		long deadline = System.currentTimeMillis() + 20_000;
		while (counter("progressCounter") < 4 && System.currentTimeMillis() < deadline)
			Thread.sleep(20);

		assertTrue(answers.contains("inProgress"), answers.toString());
		assertEquals(4, requests.size());
	}

	@Test
	void otherDeploymentsKeepTheOldDownload() throws Exception {
		ReflectionTestUtils.setField(service, "stopTBLaptop", false);

		download();

		assertEquals(List.of("m_gender", "m_UserLangMapping", "m_User", "m_village"), requestedTables());
		assertTrue(incremental(2));
		verify(users, never()).saveCentralUsers(anyString(), anyList(), any());
	}

	@Test
	void theUserMasterIsAlwaysDownloadedInFull() {
		SyncDownloadMaster table = table(3, "m_user", "UserID,UserName");
		assertNotNull(table.getLastDownloadDate());

		DownloadDataFromServerImpl.fullDownloadForLineAndVanMasters(table);

		assertNull(table.getLastDownloadDate());
	}

	@Test
	void tablesThatStoreAUserIdAreRecognised() {
		assertTrue(UserMasterDownloadService.storesUserId("m_userservicerolemapping", "USRMappingID, `UserID`"));
		assertFalse(UserMasterDownloadService.storesUserId("m_user", "UserID"));
		assertFalse(UserMasterDownloadService.storesUserId("m_village", "VillageID"));
		assertFalse(UserMasterDownloadService.storesUserId("t_childvaliddata", "ASHA_ID"), "MCTS ID");
		assertFalse(UserMasterDownloadService.storesUserId(null, null));
	}
}
