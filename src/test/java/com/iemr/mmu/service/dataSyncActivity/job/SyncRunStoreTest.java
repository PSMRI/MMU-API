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
package com.iemr.mmu.service.dataSyncActivity.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class SyncRunStoreTest {

	private SyncRunStore store;
	private JdbcTemplate jdbc;

	@BeforeEach
	void setUp() {
		store = new SyncRunStore();
		jdbc = mock(JdbcTemplate.class);
		ReflectionTestUtils.setField(store, "jdbcTemplate", jdbc);
	}

	private static Map<String, Object> row(String step, String group, Timestamp lastSent) {
		Map<String, Object> r = new HashMap<>();
		r.put("Step", step);
		r.put("GroupName", group);
		r.put("LastSent", lastSent);
		return r;
	}

	@Test
	void theLastSentTimeIsKeyedByStepAndGroup() {
		Timestamp records = Timestamp.valueOf("2026-12-17 18:16:29");
		Timestamp documents = Timestamp.valueOf("2026-12-16 09:05:00");
		when(jdbc.queryForList(anyString())).thenReturn(List.of(row("RECORDS", "Stop TB", records),
				row("DOCUMENTS", null, documents), row("RECORDS", "Consent", null)));

		Map<String, Long> lastSent = store.lastSentBySection();

		assertEquals(2, lastSent.size());
		assertEquals(records.getTime(), lastSent.get(SyncRunStore.sectionKey("RECORDS", "Stop TB")));
		assertEquals(documents.getTime(), lastSent.get(SyncRunStore.sectionKey("DOCUMENTS", null)));
	}

	@Test
	void aHistoryThatCannotBeReadGivesNoTimes() {
		when(jdbc.queryForList(anyString())).thenThrow(new DataAccessResourceFailureException("no table"));

		assertTrue(store.lastSentBySection().isEmpty());
	}
}
