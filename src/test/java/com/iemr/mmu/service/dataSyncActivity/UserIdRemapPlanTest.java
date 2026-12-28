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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.iemr.mmu.service.dataSyncActivity.UserIdRemapPlan.User;

/** STOP-966: which local users get which ID. */
class UserIdRemapPlanTest {

	private static User user(int id, String name, String employeeId) {
		return new User(id, name, employeeId, null);
	}

	private static UserIdRemapPlan plan(List<User> local, List<User> central) {
		return UserIdRemapPlan.build(local, central);
	}

	@Test
	void aUserWithCentralsIdStays() {
		UserIdRemapPlan plan = plan(List.of(user(5, "gj-1", "E1")), List.of(user(5, "gj-1", "E1")));

		assertTrue(plan.getMoves().isEmpty());
		assertTrue(plan.getKept().isEmpty());
	}

	@Test
	void aUserCreatedOnTheLaptopGetsCentralsIdByEmployeeId() {
		assertEquals(Map.of(7, 5421), plan(List.of(user(7, "GJ-474 ", "e1")),
				List.of(user(7, "other", "E2"), user(5421, "gj-474", "E1"))).getMoves());
	}

	@Test
	void aMissingEmployeeIdIsNoDifference() {
		assertEquals(Map.of(7, 5421), plan(List.of(user(7, "gj-474", " ")), List.of(user(5421, "gj-474", "E1"))).getMoves());
		assertEquals(Map.of(7, 5421), plan(List.of(user(7, "gj-474", "E1")), List.of(user(5421, "gj-474", null))).getMoves());
	}

	@Test
	void sameNameButOtherEmployeeIdIsAConflict() {
		UserIdRemapPlan plan = plan(List.of(user(7, "gj-474", "E1"), user(8, "ok", "E8")),
				List.of(user(5421, "gj-474", "E2"), user(9, "ok", "E8")));

		assertEquals(List.of("gj-474: employee ID is E1 on this laptop, E2 on central"), plan.getConflicts());
	}

	@Test
	void allConflictsAreReported() {
		assertEquals(2, plan(List.of(user(7, "a", "E1"), user(8, "b", "E2"), user(9, "laptop-only", "E3")),
				List.of(user(1, "a", "X1"), user(2, "b", "X2"))).getConflicts().size());
	}

	@Test
	void anotherEmployeeIdOnTheSameRowIsAConflictUnlessCreatedAtTheSameTime() {
		assertEquals(1, plan(List.of(user(5, "gj-1", "E1")), List.of(user(5, "gj-1", "E9"))).getConflicts().size());
		assertTrue(plan(List.of(new User(5, "gj-1", "E1", "2024-01-01 10:00:00")),
				List.of(new User(5, "gj-1", "E9", "2024-01-01 10:00:00"))).getConflicts().isEmpty());
	}

	@Test
	void aUserNotOnCentralStaysWithAWarningWhenItsIdIsFree() {
		UserIdRemapPlan plan = plan(List.of(user(7, "a", "E1")), List.of(user(1, "x", "E8")));

		assertTrue(plan.getMoves().isEmpty());
		assertTrue(plan.getConflicts().isEmpty());
		assertEquals(Set.of(7), plan.getKept());
		assertEquals(List.of("a is not on central. Create this user on central with the same user name, employee ID,"
				+ " role and villages, and run Download Masters again"), plan.getWarnings());
	}

	@Test
	void aUserNotOnCentralIsAConflictWhenCentralUsesItsId() {
		UserIdRemapPlan plan = plan(List.of(user(7, "a", "E1")), List.of(user(7, "x", "E8")));

		assertEquals(List.of("a is not on central, and its user ID 7 belongs to x there."
				+ " Create this user on central and run Download Masters again"), plan.getConflicts());
		assertTrue(plan.getMoves().isEmpty());
		assertTrue(plan.getWarnings().isEmpty());
	}

	@Test
	void aUserCreatedOnCentralLaterGetsCentralsId() {
		UserIdRemapPlan plan = plan(List.of(user(7, "a", "E1")), List.of(user(7, "x", "E8"), user(6000, "a", "E1")));

		assertEquals(Map.of(7, 6000), plan.getMoves());
		assertTrue(plan.getConflicts().isEmpty());
		assertTrue(plan.getWarnings().isEmpty());
	}

	@Test
	void usersCanTakeOverEachOthersIds() {
		assertEquals(Map.of(7, 8, 8, 7), plan(List.of(user(7, "a", "E1"), user(8, "b", "E2")),
				List.of(user(8, "a", "E1"), user(7, "b", "E2"))).getMoves());
	}

	@Test
	void aCentralIdUsedByAUserWhoStaysIsAConflict() {
		// central renamed 5421 from "old" to "gj-474", the name of a user made on the laptop
		UserIdRemapPlan plan = plan(List.of(user(7, "gj-474", null), user(5421, "old", "E1")),
				List.of(user(5421, "gj-474", "E1")));

		assertEquals(List.of("gj-474: the user ID 5421 it has on central is used by old on this laptop"),
				plan.getConflicts());
	}

	@Test
	void aUserRenamedOnCentralStays() {
		assertTrue(plan(List.of(user(5, "old", "E1")), List.of(user(5, "new", "E1"))).getMoves().isEmpty());
		assertTrue(plan(List.of(new User(5, "old", null, "2024-01-01 10:00:00")),
				List.of(new User(5, "new", null, "2024-01-01 10:00:00"))).getMoves().isEmpty());
	}
}
