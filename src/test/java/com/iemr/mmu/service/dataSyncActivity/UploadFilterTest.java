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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class UploadFilterTest {

	@Test
	void theBeneficiaryIdMappingTableUploadsOnlyProvisionedIds() {
		assertTrue(DataSyncRepository.uploadFilter("m_beneficiaryregidmapping").contains("provisioned is true"));
		assertTrue(DataSyncRepository.uploadFilter("M_BeneficiaryRegIdMapping").contains("provisioned is true"));
	}

	@Test
	void inventoryTablesAreUploadedByFacility() {
		for (String table : new String[] { "t_patientissue", "t_physicalstockentry", "t_stockadjustment",
				"t_saitemmapping", "t_stocktransfer", "t_patientreturn", "t_facilityconsumption", "t_indent",
				"t_indentorder", "t_indentissue", "t_itemstockentry", "T_ItemStockExit" })
			assertEquals(" WHERE processed != 'P' AND SyncFacilityID is not null  ",
					DataSyncRepository.uploadFilter(table), table);
	}

	@Test
	void everyOtherTableIsUploadedByVan() {
		assertEquals(" WHERE processed != 'P' AND vanID is not null ", DataSyncRepository.uploadFilter("t_benvisitdetail"));
	}
}
