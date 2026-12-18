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
package com.iemr.mmu.repo.location;

import java.util.ArrayList;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.iemr.mmu.data.location.V_get_prkngplc_dist_zone_state_from_spid;

@Repository
public interface V_get_prkngplc_dist_zone_state_from_spidRepo
		extends CrudRepository<V_get_prkngplc_dist_zone_state_from_spid, Long> {

	@Query(" SELECT Distinct v.parkingPlaceID, v.parkingPlaceName, v.districtID, v.districtName,"
			+ " v.zoneID, v.zoneName, v.stateID, v.stateName, v.blockID, v.blockName FROM V_get_prkngplc_dist_zone_state_from_spid v"
			+ " WHERE v.servicePointID =:spID AND v.providerServiceMapID =:psmID ")
	ArrayList<Object[]> getDefaultLocDetails(@Param("spID") Integer spID, @Param("psmID") Integer psmID);

}
