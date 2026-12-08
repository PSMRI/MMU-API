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
package com.iemr.mmu.repo.stoptb;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.stereotype.Repository;

/**
 * Reads the Stop TB "Clinical Assessment &amp; Diagnosis" line list for one
 * village. These rules are NOT used to filter the list; every beneficiary of the
 * village with an order (see below) is listed, and each row's {@code categories}
 * names the rules it meets (empty when none):
 *
 * <ol>
 * <li><b>{@link #CATEGORY_ABNORMAL_CXR}</b>: symptomatic or asymptomatic
 * (i.e. anyone) with an abnormal chest X-ray AND a negative Truenat result,
 * or Truenat could not be conducted.</li>
 * <li><b>{@link #CATEGORY_CXR_NOT_DONE_AT_RISK}</b>: symptomatic, or with a
 * clinical risk factor (previous TB history, TB among household contacts,
 * smoking, COPD, HIV or any other recorded risk factor), who could NOT
 * undergo a chest X-ray for any reason (pregnancy, paediatric age, other
 * clinical/operational constraints) AND a negative Truenat result, or Truenat
 * could not be conducted.</li>
 * <li><b>{@link #CATEGORY_CHILD_3_TO_14}</b>: every child aged 3 to 14 years
 * (inclusive), regardless of screening/test results.</li>
 * </ol>
 *
 * A beneficiary is listed only when they have at least
 * one non-deleted {@code tb_diagnostic_order} with an {@code external_order_id}
 * (an order created by the Stop TB referral / device integration). The latest
 * such order is returned as {@code externalOrderId} / {@code orderType}, so the
 * X-ray upload for that beneficiary links to it.
 *
 * Where the data comes from (all in db_iemr):
 * <ul>
 * <li>Village + beneficiary identity: {@code i_ben_flow_outreach} (the same
 * table the Stop TB village worklist pages over, see AMRIT-DB V133). A
 * beneficiary has one flow row per visit, so the latest row per
 * beneficiary_reg_id within the village is used.</li>
 * <li>CXR / Truenat: latest non-deleted {@code tb_stoptb_diagnostics} row per
 * beneficiary (V93, results widened in V145).</li>
 * <li>Symptoms, TB history, household contact, risk factors, HIV: latest
 * non-deleted {@code tb_screening} row (V94/V111/V124), plus the latest
 * {@code tb_stoptb_general_examination} row for its key-population risk
 * factors / HIV status.</li>
 * </ul>
 *
 * Result columns are free text written by the Stop TB form, so they are
 * matched case-insensitively on their meaning rather than one exact spelling:
 * a CXR result is abnormal when it contains "abnormal" or "suggestive" (but
 * not "not suggestive"); a Truenat result is negative when it contains
 * "not detected" or "negative".
 *
 * Every SQL string here is a compile-time constant and every filter is a bind
 * parameter (optional filters use the {@code (? IS NULL OR col = ?)} form), so
 * nothing user-supplied is ever concatenated into SQL.
 */
@Repository
public class ClinicalAssessmentRepository {

	public static final String CATEGORY_ABNORMAL_CXR = "ABNORMAL_CXR_TRUENAT_NEGATIVE_OR_NOT_DONE";
	public static final String CATEGORY_CXR_NOT_DONE_AT_RISK = "CXR_NOT_DONE_SYMPTOMATIC_OR_RISK_FACTOR";
	public static final String CATEGORY_CHILD_3_TO_14 = "CHILD_3_TO_14_YEARS";

	@Autowired
	private DataSource dataSource;

	/** One line-listed beneficiary plus the evidence that put them on the list. */
	public record ClinicalAssessmentBeneficiary(Long beneficiaryRegID, Long beneficiaryID, String beneficiaryName,
			Integer age, String gender, String dob, String phoneNo, Integer villageID, String villageName,
			String registrationDate, List<String> categories, Boolean symptomatic, Boolean hasRiskFactor,
			Boolean cxrReferred, Boolean cxrConducted, String cxrResult, String cxrNotDoneReason,
			Boolean truenatConducted, String truenatResult, String truenatNotDoneReason, String externalOrderId,
			String orderType) {
	}

	/** Filters for one search. All optional: no filter lists every beneficiary; each one given narrows it down. */
	public record SearchCriteria(Integer villageID, Long beneficiaryID, Long beneficiaryRegID, String beneficiaryName,
			int pageNo, int pageSize) {
	}

	// ---------------------------------------------------------------------
	// Rule building blocks (aliases: f = flow, dg = diagnostics,
	// sc = tb_screening, ge = general examination)
	// ---------------------------------------------------------------------

	/** Free-text value is present and is not a "none" placeholder. */
	private static final String HAS_VALUE_OPEN = "(NULLIF(TRIM(";
	private static final String HAS_VALUE_CLOSE = "),'') IS NOT NULL)";

	private static final String TRUENAT_NEGATIVE = "(LOWER(dg.truenat_result) LIKE '%not detected%' "
			+ "OR LOWER(dg.truenat_result) LIKE '%negative%')";

	/** Truenat not conducted, or the beneficiary was never sent for sputum collection (so no Truenat). */
	private static final String TRUENAT_NOT_DONE = "(dg.is_truenat_conducted = 0 "
			+ "OR dg.is_referred_for_sputum_collection = 0 "
			+ "OR " + HAS_VALUE_OPEN + "dg.reason_not_conducted_naat" + HAS_VALUE_CLOSE + ")";

	private static final String TRUENAT_NEG_OR_NOT_DONE = "(" + TRUENAT_NEGATIVE + " OR " + TRUENAT_NOT_DONE + ")";

	private static final String CXR_ABNORMAL = "(LOWER(dg.digital_chest_xray_result) LIKE '%abnormal%' "
			+ "OR (LOWER(dg.digital_chest_xray_result) LIKE '%suggestive%' "
			+ "AND LOWER(dg.digital_chest_xray_result) NOT LIKE '%not suggestive%'))";

	/** Not referred for CXR (denied) or referred but CXR not conducted — whatever the reason. */
	private static final String CXR_NOT_DONE = "(dg.is_referred_for_digital_chest_xray = 0 "
			+ "OR dg.is_digital_chest_xray_conducted = 0)";

	private static final String SYMPTOMATIC = "(sc.cough_check = 1 OR sc.fever_check = 1 OR sc.blood_check = 1 "
			+ "OR sc.weight_check = 1 OR sc.sweats_check = 1 OR sc.chest_pain = 1 OR sc.short_breath = 1 "
			+ "OR sc.shortness_of_breath = 1 OR sc.fatigue = 1 OR sc.failure_to_gain_weight = 1 "
			+ "OR sc.decreased_activity_or_playfulness = 1 OR sc.others = 1)";

	private static final String RISK_TEXT_PRESENT_SC_KP = riskText("sc.key_population_risk_factors");
	private static final String RISK_TEXT_PRESENT_SC_RF = riskText("sc.risk_factor");
	private static final String RISK_TEXT_PRESENT_GE_KP = riskText("ge.key_population_risk_factors");

	/** Previous TB, household contact, HIV positive, or any recorded clinical / key-population
	 * risk factor (smoking, COPD, diabetes, ...). */
	private static final String HAS_RISK_FACTOR = "(sc.history_check = 1 OR sc.family_check = 1 "
			+ "OR " + RISK_TEXT_PRESENT_SC_KP + " OR " + RISK_TEXT_PRESENT_SC_RF + " OR " + RISK_TEXT_PRESENT_GE_KP
			+ " OR LOWER(CAST(sc.hiv_status AS CHAR)) LIKE '%positive%' OR LOWER(CAST(sc.hiv_status AS CHAR)) = 'reactive'"
			+ " OR LOWER(ge.hiv_status) LIKE '%positive%' OR LOWER(ge.hiv_status) = 'reactive')";

	private static final String AGE_YEARS = "COALESCE(TIMESTAMPDIFF(YEAR, f.ben_dob, CURDATE()), f.ben_age_val)";

	private static String riskText(String column) {
		return "(" + HAS_VALUE_OPEN + column + HAS_VALUE_CLOSE + " AND LOWER(TRIM(" + column + ")) NOT IN "
				+ "('no','na','n/a','nil','null','[]','{}') AND LOWER(TRIM(" + column + ")) NOT LIKE 'none%')";
	}

	// Placeholders in order: [1][2] villageID, [3][4] beneficiaryID, [5][6] beneficiaryRegID, [7][8] name pattern.
	private static final String LISTED_BENEFICIARIES = "SELECT * FROM ( "
			+ "SELECT "
			+ "  f.beneficiary_reg_id AS benRegId, "
			+ "  f.beneficiary_id AS beneficiaryId, "
			+ "  f.ben_name AS benName, "
			+ "  " + AGE_YEARS + " AS ageYears, "
			+ "  f.ben_gender AS gender, "
			+ "  f.ben_dob AS dob, "
			+ "  f.ben_phone_no AS phoneNo, "
			+ "  f.villageID AS villageId, "
			+ "  f.village AS villageName, "
			+ "  f.registrationDate AS registrationDate, "
			+ "  dg.is_referred_for_digital_chest_xray AS cxrReferred, "
			+ "  dg.is_digital_chest_xray_conducted AS cxrConducted, "
			+ "  dg.digital_chest_xray_result AS cxrResult, "
			+ "  COALESCE(NULLIF(TRIM(dg.reason_not_conducted_chest_xray_other),''), "
			+ "     NULLIF(TRIM(dg.reason_not_conducted_chest_xray),''), "
			+ "     NULLIF(TRIM(dg.reason_for_denial_chest_xray_other),''), "
			+ "     NULLIF(TRIM(dg.reason_for_denial_chest_xray),'')) AS cxrNotDoneReason, "
			+ "  dg.is_truenat_conducted AS truenatConducted, "
			+ "  dg.truenat_result AS truenatResult, "
			+ "  COALESCE(NULLIF(TRIM(dg.reason_not_conducted_naat_other),''), "
			+ "     NULLIF(TRIM(dg.reason_not_conducted_naat),''), "
			+ "     NULLIF(TRIM(dg.reason_for_denial_sputum_other),''), "
			+ "     NULLIF(TRIM(dg.reason_for_denial_sputum),'')) AS truenatNotDoneReason, "
			+ "  ord.external_order_id AS externalOrderId, "
			+ "  ord.order_type AS orderType, "
			+ "  IF(" + SYMPTOMATIC + ", 1, 0) AS symptomatic, "
			+ "  IF(" + HAS_RISK_FACTOR + ", 1, 0) AS hasRiskFactor, "
			+ "  IF(" + CXR_ABNORMAL + " AND " + TRUENAT_NEG_OR_NOT_DONE + ", 1, 0) AS cat1, "
			+ "  IF((" + SYMPTOMATIC + " OR " + HAS_RISK_FACTOR + ") AND " + CXR_NOT_DONE + " AND "
			+ TRUENAT_NEG_OR_NOT_DONE + ", 1, 0) AS cat2, "
			+ "  IF(" + AGE_YEARS + " BETWEEN 3 AND 14, 1, 0) AS cat3 "
			+ "FROM i_ben_flow_outreach f "
			// latest flow row per beneficiary within the village (one row per visit otherwise)
			+ "JOIN (SELECT MAX(x.ben_flow_id) AS ben_flow_id FROM i_ben_flow_outreach x "
			+ "      WHERE (? IS NULL OR x.villageID = ?) AND COALESCE(x.deleted, 0) = 0 AND x.beneficiary_reg_id IS NOT NULL "
			+ "        AND (? IS NULL OR x.beneficiary_id = ?) "
			+ "        AND (? IS NULL OR x.beneficiary_reg_id = ?) "
			+ "      GROUP BY x.beneficiary_reg_id) lf ON lf.ben_flow_id = f.ben_flow_id "
			// only beneficiaries with an order (external_order_id set); the latest one is returned
			+ "JOIN (SELECT o2.beneficiary_id, MAX(o2.id) AS id FROM tb_diagnostic_order o2 "
			+ "      WHERE o2.external_order_id IS NOT NULL AND COALESCE(o2.deleted, 0) = 0 "
			+ "      GROUP BY o2.beneficiary_id) lo ON lo.beneficiary_id = f.beneficiary_id "
			+ "JOIN tb_diagnostic_order ord ON ord.id = lo.id "
			// latest non-deleted row per beneficiary, computed once per table and hash-joined
			// (a correlated MAX(id) subquery per flow row re-scanned these tables ~40k times)
			+ "LEFT JOIN (SELECT d2.ben_reg_id, MAX(d2.id) AS id FROM tb_stoptb_diagnostics d2 "
			+ "      WHERE COALESCE(d2.deleted, 0) = 0 GROUP BY d2.ben_reg_id) ldg "
			+ "      ON ldg.ben_reg_id = f.beneficiary_reg_id "
			+ "LEFT JOIN tb_stoptb_diagnostics dg ON dg.id = ldg.id "
			+ "LEFT JOIN (SELECT s2.ben_reg_id, MAX(s2.id) AS id FROM tb_screening s2 "
			+ "      WHERE COALESCE(s2.deleted, 0) = 0 GROUP BY s2.ben_reg_id) lsc "
			+ "      ON lsc.ben_reg_id = f.beneficiary_reg_id "
			+ "LEFT JOIN tb_screening sc ON sc.id = lsc.id "
			+ "LEFT JOIN (SELECT g2.beneficiary_reg_id, MAX(g2.id) AS id FROM tb_stoptb_general_examination g2 "
			+ "      WHERE COALESCE(g2.deleted, 0) = 0 GROUP BY g2.beneficiary_reg_id) lge "
			+ "      ON lge.beneficiary_reg_id = f.beneficiary_reg_id "
			+ "LEFT JOIN tb_stoptb_general_examination ge ON ge.id = lge.id "
			// name is matched on the latest visit only: filtering inside lf would let MAX() pick an older
			// visit whose name matched, returning stale demographics
			+ "WHERE (? IS NULL OR f.ben_name LIKE ?) "
			// No eligibility filter: every beneficiary of the village with an order is listed. cat1-3 are
			// still computed so each row's "categories" says which rules it meets (empty when none).
			+ ") t";

	private static final String COUNT_SQL = "SELECT COUNT(*) FROM (" + LISTED_BENEFICIARIES + ") c";

	// Two more placeholders: [9] LIMIT, [10] OFFSET.
	private static final String PAGE_SQL = LISTED_BENEFICIARIES
			+ " ORDER BY t.registrationDate DESC, t.benRegId DESC LIMIT ? OFFSET ?";

	private JdbcTemplate getJdbcTemplate() {
		return new JdbcTemplate(dataSource);
	}

	public long count(SearchCriteria criteria) {
		Long count = getJdbcTemplate().query(COUNT_SQL, filterSetter(criteria, false),
				rs -> rs.next() ? rs.getLong(1) : 0L);
		return count == null ? 0L : count;
	}

	public List<ClinicalAssessmentBeneficiary> find(SearchCriteria criteria) {
		return getJdbcTemplate().query(PAGE_SQL, filterSetter(criteria, true), (rs, rowNum) -> mapRow(rs));
	}

	private PreparedStatementSetter filterSetter(SearchCriteria c, boolean paged) {
		return (PreparedStatement ps) -> {
			int i = 1;
			if (c.villageID() == null) {
				ps.setNull(i++, Types.INTEGER);
				ps.setNull(i++, Types.INTEGER);
			} else {
				ps.setInt(i++, c.villageID());
				ps.setInt(i++, c.villageID());
			}
			i = setOptionalLong(ps, i, c.beneficiaryID());
			i = setOptionalLong(ps, i, c.beneficiaryRegID());
			String namePattern = c.beneficiaryName() == null ? null : "%" + escapeLike(c.beneficiaryName()) + "%";
			ps.setString(i++, namePattern);
			ps.setString(i++, namePattern);
			if (paged) {
				ps.setInt(i++, c.pageSize());
				ps.setInt(i, (c.pageNo() - 1) * c.pageSize());
			}
		};
	}

	private static int setOptionalLong(PreparedStatement ps, int index, Long value) throws SQLException {
		if (value == null) {
			ps.setNull(index, Types.BIGINT);
			ps.setNull(index + 1, Types.BIGINT);
		} else {
			ps.setLong(index, value);
			ps.setLong(index + 1, value);
		}
		return index + 2;
	}

	/** Makes user-typed %, _ and \ match literally inside LIKE (MySQL's default escape is \). */
	static String escapeLike(String value) {
		return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
	}

	private ClinicalAssessmentBeneficiary mapRow(ResultSet rs) throws SQLException {
		List<String> categories = new ArrayList<>(3);
		if (rs.getInt("cat1") == 1) {
			categories.add(CATEGORY_ABNORMAL_CXR);
		}
		if (rs.getInt("cat2") == 1) {
			categories.add(CATEGORY_CXR_NOT_DONE_AT_RISK);
		}
		if (rs.getInt("cat3") == 1) {
			categories.add(CATEGORY_CHILD_3_TO_14);
		}
		Timestamp dob = rs.getTimestamp("dob");
		Timestamp registrationDate = rs.getTimestamp("registrationDate");
		return new ClinicalAssessmentBeneficiary(
				rs.getObject("benRegId", Long.class),
				rs.getObject("beneficiaryId", Long.class),
				rs.getString("benName"),
				rs.getObject("ageYears", Integer.class),
				rs.getString("gender"),
				dob == null ? null : dob.toLocalDateTime().toLocalDate().toString(),
				rs.getString("phoneNo"),
				rs.getObject("villageId", Integer.class),
				rs.getString("villageName"),
				registrationDate == null ? null : registrationDate.toLocalDateTime().toString(),
				categories,
				rs.getInt("symptomatic") == 1,
				rs.getInt("hasRiskFactor") == 1,
				toBoolean(rs, "cxrReferred"),
				toBoolean(rs, "cxrConducted"),
				rs.getString("cxrResult"),
				rs.getString("cxrNotDoneReason"),
				toBoolean(rs, "truenatConducted"),
				rs.getString("truenatResult"),
				rs.getString("truenatNotDoneReason"),
				rs.getString("externalOrderId"),
				rs.getString("orderType"));
	}

	/** TINYINT(1) columns: null stays null (not recorded), anything non-zero is true. */
	private static Boolean toBoolean(ResultSet rs, String column) throws SQLException {
		int value = rs.getInt(column);
		return rs.wasNull() ? null : value != 0;
	}
}
