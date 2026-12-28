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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * STOP-966: which users of this laptop must get another UserID before central's user master is written over the
 * local one. A user created on the laptop has a laptop-made ID that belongs to somebody else on central.
 * <ul>
 * <li>central has the user (same user name): the user gets central's ID</li>
 * <li>central does not have the user: the user gets an ID from this van's reserved block, which central never
 * hands out</li>
 * <li>same user name but another employee ID: may be another person, so it is a conflict that somebody has to
 * solve. With a conflict no user may be changed</li>
 * </ul>
 * The phone is not compared: many users have the same dummy number.
 * <p>
 * No database access here, only the rules.
 */
final class UserIdRemapPlan {

	/** Far above central's IDs and inside a signed INT, also on the tablet. */
	static final int RESERVED_START = 100_000_000;
	static final int RESERVED_PER_VAN = 1000;
	private static final long RESERVED_END = 2_000_000_000L;

	/** What is compared of a user. createdDate as text, null when not known. */
	record User(int id, String userName, String employeeId, String createdDate) {
	}

	private final Map<Integer, Integer> moves = new LinkedHashMap<>();
	private final List<String> conflicts = new ArrayList<>();
	private final Set<Integer> notOnCentral = new HashSet<>();

	private UserIdRemapPlan() {
	}

	static UserIdRemapPlan build(Collection<User> localUsers, Collection<User> centralUsers, Integer vanID) {
		Map<Integer, User> centralById = new HashMap<>();
		Map<String, User> centralByName = new HashMap<>();
		for (User c : centralUsers) {
			centralById.put(c.id(), c);
			if (!isBlank(c.userName()))
				centralByName.put(key(c.userName()), c);
		}

		UserIdRemapPlan plan = new UserIdRemapPlan();
		List<Integer> needReservedId = new ArrayList<>();
		Map<Integer, User> localById = new LinkedHashMap<>();
		for (User local : localUsers) {
			localById.put(local.id(), local);
			User sameName = isBlank(local.userName()) ? null : centralByName.get(key(local.userName()));
			if (sameName != null) {
				boolean sameRow = sameName.id() == local.id();
				// same row and created at the same time: central only corrected the employee ID
				if (differentEmployee(local, sameName) && !(sameRow && sameCreatedDate(local, sameName)))
					plan.conflicts.add(local.userName().trim() + ": employee ID is " + local.employeeId().trim()
							+ " on this laptop, " + sameName.employeeId().trim() + " on central");
				else if (!sameRow)
					plan.moves.put(local.id(), sameName.id());
			} else if (!isSameRecord(local, centralById.get(local.id()))) {
				if (isReservedFor(local.id(), vanID))
					plan.notOnCentral.add(local.id());
				else
					needReservedId.add(local.id());
			}
		}
		plan.findOccupiedIds(localById, needReservedId);
		if (plan.conflicts.isEmpty())
			plan.assignReservedIds(needReservedId, localById.keySet(), vanID);
		return plan;
	}

	/** A user cannot take an ID that a user who stays is using. */
	private void findOccupiedIds(Map<Integer, User> localById, List<Integer> needReservedId) {
		for (Map.Entry<Integer, Integer> move : moves.entrySet()) {
			User owner = localById.get(move.getValue());
			if (owner != null && !moves.containsKey(owner.id()) && !needReservedId.contains(owner.id()))
				conflicts.add(localById.get(move.getKey()).userName().trim() + ": the user ID " + move.getValue()
						+ " it has on central is used by " + owner.userName() + " on this laptop");
		}
	}

	private void assignReservedIds(List<Integer> userIds, Set<Integer> localIds, Integer vanID) {
		if (userIds.isEmpty())
			return;
		if (vanID == null || vanID <= 0 || reservedStart(vanID) + RESERVED_PER_VAN > RESERVED_END)
			throw new IllegalStateException("No reserved user IDs for van " + vanID);
		int next = 1;
		for (Integer id : userIds) {
			while (next < RESERVED_PER_VAN && localIds.contains((int) reservedStart(vanID) + next))
				next++;
			if (next >= RESERVED_PER_VAN)
				throw new IllegalStateException("The reserved user IDs of van " + vanID + " are used up");
			int reserved = (int) reservedStart(vanID) + next++;
			moves.put(id, reserved);
			notOnCentral.add(reserved);
		}
	}

	private static long reservedStart(int vanID) {
		return RESERVED_START + (long) vanID * RESERVED_PER_VAN;
	}

	private static boolean isReservedFor(int id, Integer vanID) {
		return vanID != null && id > reservedStart(vanID) && id < reservedStart(vanID) + RESERVED_PER_VAN;
	}

	/** A missing employee ID says nothing, so it is not a difference. */
	private static boolean differentEmployee(User a, User b) {
		return !isBlank(a.employeeId()) && !isBlank(b.employeeId())
				&& !key(a.employeeId()).equals(key(b.employeeId()));
	}

	private static boolean sameEmployee(User a, User b) {
		return !isBlank(a.employeeId()) && !isBlank(b.employeeId())
				&& key(a.employeeId()).equals(key(b.employeeId()));
	}

	private static boolean sameCreatedDate(User a, User b) {
		return a.createdDate() != null && a.createdDate().equals(b.createdDate());
	}

	/** The local row came from this central row, and central renamed the user since. */
	private static boolean isSameRecord(User local, User central) {
		return central != null
				&& (isBlank(local.userName()) || sameEmployee(local, central) || sameCreatedDate(local, central));
	}

	private static String key(String value) {
		return value.trim().toLowerCase(Locale.ROOT);
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}

	/** Old UserID to new UserID. */
	Map<Integer, Integer> getMoves() {
		return moves;
	}

	/** Why the user master must not be saved, one text per user; empty when it can be. */
	List<String> getConflicts() {
		return conflicts;
	}

	/** Final UserIDs of the rows central's data must not touch. */
	Set<Integer> getKept() {
		return notOnCentral;
	}
}
