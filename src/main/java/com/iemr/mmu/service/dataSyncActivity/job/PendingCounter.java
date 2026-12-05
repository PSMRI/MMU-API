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

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.iemr.mmu.service.dataSyncActivity.DataSyncRepository;

/**
 * How much is waiting to go to the central server. Counting reads every upload table, so the result is kept for
 * a short time; a finished run clears it.
 */
@Service
public class PendingCounter {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	private static final long KEEP_MS = 60_000L;

	@Autowired
	private RecordUploadStep recordUploadStep;

	@Autowired
	private DataSyncRepository dataSyncRepository;

	private volatile JSONObject cached;
	private volatile long cachedAt;

	public void invalidate() {
		cached = null;
	}

	/** records: rows waiting (including rows central rejected); needsAttention: rows central rejected. */
	public JSONObject summary() {
		JSONObject c = cached;
		if (c != null && System.currentTimeMillis() - cachedAt < KEEP_MS)
			return c;
		JSONObject s = new JSONObject();
		s.put("records", countRecords());
		s.put("needsAttention", countRejected());
		cached = s;
		cachedAt = System.currentTimeMillis();
		return s;
	}

	/** True when at least one row is waiting. Stops at the first table that has one. */
	public boolean anythingPending() {
		try {
			Set<String> seen = new HashSet<>();
			for (RecordUploadStep.UploadTable t : recordUploadStep.uploadTables()) {
				if (!seen.add((t.getSchemaName() + "." + t.getTableName()).toLowerCase()))
					continue;
				try {
					if (dataSyncRepository.countPendingUpload(t.getSchemaName(), t.getTableName()) > 0)
						return true;
				} catch (Exception e) {
					logger.debug("Pending check skipped for {}: {}", t.getTableName(), e.getMessage());
				}
			}
		} catch (Exception e) {
			logger.warn("Pending check failed: {}", e.getMessage());
		}
		return false;
	}

	private long countRecords() {
		long total = 0;
		try {
			Set<String> seen = new HashSet<>();
			for (RecordUploadStep.UploadTable t : recordUploadStep.uploadTables()) {
				if (!seen.add((t.getSchemaName() + "." + t.getTableName()).toLowerCase()))
					continue;
				try {
					total += dataSyncRepository.countPendingUpload(t.getSchemaName(), t.getTableName());
				} catch (Exception e) {
					logger.debug("Pending count skipped for {}: {}", t.getTableName(), e.getMessage());
				}
			}
		} catch (Exception e) {
			logger.warn("Pending count failed: {}", e.getMessage());
		}
		return total;
	}

	private long countRejected() {
		long total = 0;
		try {
			List<Map<String, Object>> failures = dataSyncRepository.getSyncFailures();
			for (Map<String, Object> f : failures)
				total += ((Number) f.get("failedRows")).longValue();
		} catch (Exception e) {
			logger.warn("Rejected row count failed: {}", e.getMessage());
		}
		return total;
	}
}
