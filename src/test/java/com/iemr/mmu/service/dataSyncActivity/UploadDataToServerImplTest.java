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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import com.iemr.mmu.data.syncActivity_syncLayer.DataSyncGroups;
import com.iemr.mmu.data.syncActivity_syncLayer.SyncUtilityClass;
import com.iemr.mmu.repo.syncActivity_syncLayer.DataSyncGroupsRepo;
import com.iemr.mmu.repo.syncActivity_syncLayer.SyncUtilityClassRepo;

class UploadDataToServerImplTest {

	@Mock
	private DataSyncGroupsRepo dataSyncGroupsRepo;
	@Mock
	private SyncUtilityClassRepo syncutilityClassRepo;

	@InjectMocks
	private UploadDataToServerImpl service;

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);
	}

	private DataSyncGroups group() {
		DataSyncGroups group = new DataSyncGroups();
		group.setSyncTableGroupID(1);
		group.setSyncTableGroupName("Beneficiary");
		return group;
	}

	private SyncUtilityClass table(String tableName) {
		SyncUtilityClass table = new SyncUtilityClass();
		table.setSchemaName("db_iemr");
		table.setTableName(tableName);
		table.setVanColumnName("VanSerialNo,BeneficiaryRegID");
		table.setServerColumnName("VanSerialNo,BeneficiaryRegID");
		table.setVanAutoIncColumnName("VanSerialNo");
		return table;
	}

	private List<Map<String, Object>> rows(int count) {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (int i = 1; i <= count; i++) {
			Map<String, Object> row = new HashMap<>();
			row.put("VanSerialNo", i);
			rows.add(row);
		}
		return rows;
	}

	@Nested
	@DisplayName("sync helpers")
	class Helpers {

		@Test
		void getVanAndServerColumnList_readsTheTablesOfAGroup() throws Exception {
			List<SyncUtilityClass> tables = List.of(table("i_beneficiary"));
			when(syncutilityClassRepo.findBySyncTableGroupIDAndDeletedOrderBySyncTableDetailID(1, false))
					.thenReturn(tables);

			assertEquals(tables, service.getVanAndServerColumnList(1));
		}

		@Test
		void getVanSerialNoListForSyncedData_joinsTheVanSerialNumbersWithCommas() throws Exception {
			assertEquals("1,2,3", service.getVanSerialNoListForSyncedData("VanSerialNo", rows(3)).toString());
			assertEquals("", service.getVanSerialNoListForSyncedData("VanSerialNo", new ArrayList<>()).toString());
		}

		@Test
		void getDataSyncGroups_returnsAnEmptyListWhenNoneAreConfigured() {
			when(dataSyncGroupsRepo.findByDeleted(false)).thenReturn(null);
			assertTrue(service.getDataSyncGroups().isEmpty());
		}

		@Test
		void getDataSyncGroupDetails_serialisesTheConfiguredGroups() {
			when(dataSyncGroupsRepo.findByDeleted(false)).thenReturn(new ArrayList<>(List.of(group())));
			assertTrue(service.getDataSyncGroupDetails().contains("Beneficiary"));

			when(dataSyncGroupsRepo.findByDeleted(false)).thenReturn(null);
			assertNull(service.getDataSyncGroupDetails());
		}

		@Test
		void syncResult_carriesTheOutcomeOfOneTable() {
			SyncResult result = new SyncResult("db_iemr", "i_beneficiary", "1", "nurse", false, "duplicate row");

			assertEquals("db_iemr", result.getSchemaName());
			assertEquals("i_beneficiary", result.getTableName());
			assertEquals("1", result.getVanSerialNo());
			assertEquals("nurse", result.getSyncedBy());
			assertEquals(false, result.isSuccess());
			assertEquals("duplicate row", result.getReason());

			result.setSuccess(true);
			assertEquals(true, result.isSuccess());

			SyncResult same = new SyncResult("db_iemr", "i_beneficiary", "1", "nurse", true, "duplicate row");
			assertEquals(same, result);
			assertEquals(same.hashCode(), result.hashCode());
			assertTrue(result.toString().contains("i_beneficiary"));

			result.setSchemaName("db_identity");
			result.setTableName("m_beneficiaryregidmapping");
			result.setVanSerialNo("2");
			result.setSyncedBy("doctor");
			result.setReason(null);
			org.junit.jupiter.api.Assertions.assertNotEquals(same, result);
		}
	}
}
