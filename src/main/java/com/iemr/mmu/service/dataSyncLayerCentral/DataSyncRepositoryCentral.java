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
package com.iemr.mmu.service.dataSyncLayerCentral;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.iemr.mmu.data.syncActivity_syncLayer.SyncUploadDataDigester;

@Service
public class DataSyncRepositoryCentral {
    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbcTemplate;

    private JdbcTemplate getJdbcTemplate() {
        if (this.jdbcTemplate == null) {
            this.jdbcTemplate = new JdbcTemplate(dataSource);
        }
        return this.jdbcTemplate;
    }

    private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

    private static final Set<String> VALID_SCHEMAS = Set.of("public", "db_iemr", "db_identity","apl_db_iemr","apl_db_identity","db_iemr_sync","db_identity_sync");

    private static final Set<String> VALID_TABLES = Set.of(
            "m_beneficiaryregidmapping", "i_beneficiaryaccount", "i_beneficiaryaddress", "i_beneficiarycontacts",
            "i_beneficiarydetails", "i_beneficiaryfamilymapping", "i_beneficiaryidentity", "i_beneficiarymapping",
            "t_benvisitdetail", "t_phy_anthropometry", "t_phy_vitals", "t_benadherence", "t_anccare", "t_pnccare",
            "t_ncdscreening", "t_ncdcare", "i_ben_flow_outreach", "t_covid19", "t_idrsdetails", "t_physicalactivity",
            "t_phy_generalexam", "t_phy_headtotoe", "t_sys_obstetric", "t_sys_gastrointestinal", "t_sys_cardiovascular",
            "t_sys_respiratory", "t_sys_centralnervous", "t_sys_musculoskeletalsystem", "t_sys_genitourinarysystem",
            "t_ancdiagnosis", "t_ncddiagnosis", "t_pncdiagnosis", "t_benchiefcomplaint", "t_benclinicalobservation",
            "t_prescription", "t_prescribeddrug", "t_lab_testorder", "t_benreferdetails",
            "t_lab_testresult", "t_physicalstockentry", "t_patientissue", "t_facilityconsumption", "t_itemstockentry",
            "t_itemstockexit", "t_benmedhistory", "t_femaleobstetrichistory", "t_benmenstrualdetails",
            "t_benpersonalhabit", "t_childvaccinedetail1", "t_childvaccinedetail2", "t_childoptionalvaccinedetail",
            "t_ancwomenvaccinedetail", "t_childfeedinghistory", "t_benallergyhistory", "t_bencomorbiditycondition",
            "t_benmedicationhistory", "t_benfamilyhistory", "t_perinatalhistory", "t_developmenthistory",
            "t_cancerfamilyhistory", "t_cancerpersonalhistory", "t_cancerdiethistory", "t_cancerobstetrichistory",
            "t_cancervitals", "t_cancersignandsymptoms", "t_cancerlymphnode", "t_canceroralexamination",
            "t_cancerbreastexamination", "t_cancerabdominalexamination", "t_cancergynecologicalexamination",
            "t_cancerdiagnosis", "t_cancerimageannotation", "i_beneficiaryimage", "t_stockadjustment",
            "t_stocktransfer", "t_patientreturn", "t_indent", "t_indentissue", "t_indentorder", "t_saitemmapping",
            "tb_screening", "tb_suspected", "tb_confirmed_cases", "tb_stoptb_diagnostics",
            "tb_stoptb_general_examination", "tb_stoptb_general_opd", "tb_stoptb_visit", "i_householddetails",
            // Diagnostic-device integration (X-ray/TrueNat orders + results + attachments) —
            // added to FLW-API after this allowlist was last updated, so syncing these was
            // silently rejected by isValidTableName() even though FLW-API now correctly
            // stamps VanID/VanSerialNo on all three (see DiagnosticOrder/DiagnosticResult/
            // DiagnosticDocument). tb_diagnostic_provider_token deliberately excluded — it's
            // local EMRLite auth/session state, not beneficiary data, and shouldn't sync.
            "tb_diagnostic_order", "tb_diagnostic_result", "tb_diagnostic_document",
            // Also missing despite being registered van-side for Stop TB — same silent-reject
            // gap as above, found during the full Stop TB sync gap analysis.
            "i_beneficiarydetails_rmnch", "i_bornbirthdeatils",
            // Dynamic Form module (Counselling / contact-tracing forms) — the response tables
            // hold actual per-beneficiary submitted answers and need to sync; the 7 form-
            // definition/structure tables (t_dynamic_form, t_form_version, t_form_section,
            // t_question_option, t_question_validation, t_option_condition, t_section_question)
            // are seeded once at startup and deliberately NOT registered here — they're
            // reference data, not per-van transactional records.
            "t_form_response", "t_section_response", "t_question_response");

    private boolean isValidDatabaseIdentifierCharacter(String identifier) {
        return identifier != null && identifier.matches("^[a-zA-Z_][a-zA-Z0-9_]*$");
    }

    private boolean isValidSchemaName(String schemaName) {
        return VALID_SCHEMAS.contains(schemaName.toLowerCase());
    }

    private boolean isValidTableName(String tableName) {
        return VALID_TABLES.contains(tableName.toLowerCase());
    }

    private boolean isValidColumnNamesList(String columnNames) {
    if (columnNames == null || columnNames.trim().isEmpty()) {
        return false;
    }
    logger.info("Validating column names: {}", columnNames);
    for (String col : columnNames.split(",")) {
        String trimmed = col.trim();

        // Handle date_format(...) style
        if (trimmed.toLowerCase().startsWith("date_format(")) {
            int openParenIndex = trimmed.indexOf("(");
            int commaIndex = trimmed.indexOf(",", openParenIndex);
            if (commaIndex > 0) {
                trimmed = trimmed.substring(openParenIndex + 1, commaIndex).trim();
            }
        }

        if (!isValidDatabaseIdentifierCharacter(trimmed)) {
            return false;
        }
    }
    return true;
}


    public int checkRecordIsAlreadyPresentOrNot(String schemaName, String tableName, String vanSerialNo, String vanID,
            String vanAutoIncColumnName, int syncFacilityID) {
              logger.info("Checking record presence: schema={}, table={}, vanSerialNo={}, vanID={}, column={}, syncFacilityID={}",
                schemaName, tableName, vanSerialNo, vanID, vanAutoIncColumnName, syncFacilityID);
        jdbcTemplate = getJdbcTemplate();
        List<Object> params = new ArrayList<>();

        if (!isValidSchemaName(schemaName) || !isValidTableName(tableName) ||
                !isValidDatabaseIdentifierCharacter(vanAutoIncColumnName)) {
            logger.error("Invalid identifiers: schema={}, table={}, column={}", schemaName, tableName,
                    vanAutoIncColumnName);
            throw new IllegalArgumentException("Invalid identifiers provided.");
        }

        StringBuilder queryBuilder = new StringBuilder("SELECT ")
                .append(vanAutoIncColumnName).append(" FROM ")
                .append(schemaName).append(".").append(tableName).append(" WHERE VanSerialNo = ?");
        logger.info("Constructed query: {}", queryBuilder.toString());
        params.add(vanSerialNo);
        logger.info("Table name="+tableName.toLowerCase());
        if (List.of("t_patientissue", "t_physicalstockentry", "t_stockadjustment", "t_saitemmapping",
                "t_stocktransfer", "t_patientreturn", "t_facilityconsumption", "t_indent",
                "t_indentorder", "t_indentissue", "t_itemstockentry", "t_itemstockexit")
                .contains(tableName.toLowerCase()) && syncFacilityID > 0) {
                    logger.info("If block");
            queryBuilder.append(" AND SyncFacilityID = ?");
            params.add(syncFacilityID);
        } else {
            logger.info("Else part");
            queryBuilder.append(" AND VanID = ?");
            params.add(vanID);
        }

        try {
            List<Map<String, Object>> resultSet = jdbcTemplate.queryForList(queryBuilder.toString(), params.toArray());
            return (resultSet != null && !resultSet.isEmpty()) ? 1 : 0;
        } catch (Exception e) {
            logger.error("Error checking record presence: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to check record existence: " + e.getMessage(), e);
        }
    }

    private final Map<String, Set<String>> columnNamesByTable = new ConcurrentHashMap<>();

    /**
     * Lower-case column names of a central table, read once per table and kept for the life of the service.
     */
    public Set<String> getColumnNamesLowerCase(String schemaName, String tableName) {
        if (!isValidSchemaName(schemaName) || !isValidDatabaseIdentifierCharacter(tableName)) {
            throw new IllegalArgumentException("Invalid identifiers provided.");
        }
        String key = schemaName.toLowerCase(Locale.ROOT) + "." + tableName.toLowerCase(Locale.ROOT);
        return columnNamesByTable.computeIfAbsent(key, k -> {
            List<String> names = getJdbcTemplate().queryForList(
                    "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?",
                    String.class, schemaName, tableName);
            Set<String> lower = new HashSet<>();
            for (String name : names)
                lower.add(name.toLowerCase(Locale.ROOT));
            return lower;
        });
    }

    /**
     * Central ID of a row a van uploaded earlier, found by the van's own ID (VanSerialNo) and the van; null if that
     * row is not on central (yet).
     */
    public Long findCentralIdOfVanRow(String schemaName, String tableName, String idColumn, Object vanSerialNo,
            String vanID) {
        if (!isValidSchemaName(schemaName) || !isValidDatabaseIdentifierCharacter(tableName)
                || !isValidDatabaseIdentifierCharacter(idColumn)) {
            throw new IllegalArgumentException("Invalid identifiers provided.");
        }
        List<Long> ids = getJdbcTemplate().queryForList("SELECT " + idColumn + " FROM " + schemaName + "." + tableName
                + " WHERE VanSerialNo = ? AND VanID = ? ORDER BY " + idColumn + " DESC LIMIT 1", Long.class,
                String.valueOf(vanSerialNo), vanID);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * A van row uploaded by central 3.8.x / 3.9.x: saved without VanSerialNo, so findCentralIdOfVanRow cannot find
     * it. centralId set: the row was found and now carries the van's ID. Both null: no such row. reason set: rows
     * were found but none was claimed.
     */
    public record EmptyLabelClaim(Long centralId, String reason) {
        static final EmptyLabelClaim NONE = new EmptyLabelClaim(null, null);
    }

    /**
     * Finds the one row of this van with this VisitCode and beneficiary whose VanSerialNo is empty, and writes the
     * van's ID into it (and, for a prescription, the central ID of its visit). Several such rows: nothing is written,
     * since it cannot be told which one is the van's.
     */
    public EmptyLabelClaim claimEmptyLabelRow(String schemaName, String tableName, String idColumn,
            Object vanSerialNo, String vanID, Object visitCode, Object beneficiaryRegID, Object centralBenVisitID) {
        if (!isValidSchemaName(schemaName) || !isValidDatabaseIdentifierCharacter(tableName)
                || !isValidDatabaseIdentifierCharacter(idColumn)) {
            throw new IllegalArgumentException("Invalid identifiers provided.");
        }
        if (vanSerialNo == null || vanID == null || visitCode == null || beneficiaryRegID == null)
            return EmptyLabelClaim.NONE;
        String table = schemaName + "." + tableName;
        List<Long> ids = getJdbcTemplate().queryForList("SELECT " + idColumn + " FROM " + table
                + " WHERE VanID = ? AND VisitCode = ? AND BeneficiaryRegID = ? AND VanSerialNo IS NULL"
                + " AND (Deleted IS NULL OR Deleted = 0)", Long.class,
                vanID, String.valueOf(visitCode), String.valueOf(beneficiaryRegID));
        if (ids.isEmpty())
            return EmptyLabelClaim.NONE;
        if (ids.size() > 1)
            return new EmptyLabelClaim(null, ids.size() + " " + tableName + " rows of VisitCode " + visitCode
                    + " have no VanSerialNo on central; cannot tell which one is van ID " + vanSerialNo);

        Long centralId = ids.get(0);
        boolean setVisit = centralBenVisitID != null && "t_prescription".equalsIgnoreCase(tableName);
        String update = "UPDATE " + table + " SET VanSerialNo = ?" + (setVisit ? ", BenVisitID = ?" : "")
                + " WHERE " + idColumn + " = ? AND VanSerialNo IS NULL";
        Object[] params = setVisit ? new Object[] { String.valueOf(vanSerialNo), centralBenVisitID, centralId }
                : new Object[] { String.valueOf(vanSerialNo), centralId };
        int updated = getJdbcTemplate().update(update, params);
        if (updated != 1)
            return new EmptyLabelClaim(null, tableName + " " + centralId + " changed during sync; sent again on next upload");
        logger.info("[EMPTY-LABEL-CLAIM] {} {}={} (VisitCode {}, ben {}): VanSerialNo set to {} for van {}{}", table,
                idColumn, centralId, visitCode, beneficiaryRegID, vanSerialNo, vanID,
                setVisit ? ", BenVisitID set to " + centralBenVisitID : "");
        return new EmptyLabelClaim(centralId, null);
    }

    public int[] syncDataToCentralDB(String schema, String tableName, String serverColumns, String query,
            List<Object[]> syncDataList) {
        jdbcTemplate = getJdbcTemplate();
        try {
            
            return jdbcTemplate.batchUpdate(query, syncDataList);
        } catch (Exception e) {
            logger.error("Batch sync failed for table {}: {}", tableName, e.getMessage(), e);
            throw new RuntimeException("Batch sync failed: " + e.getMessage(), e);
        }
    }

    public List<Map<String, Object>> getMasterDataFromTable(String schema, String table, String columnNames,
            String masterType, Timestamp lastDownloadDate, Integer vanID, Integer psmID) {
        jdbcTemplate = getJdbcTemplate();
        List<Object> params = new ArrayList<>();

        if (!isValidSchemaName(schema) || !isValidTableName(table) || !isValidColumnNamesList(columnNames)) {
            throw new IllegalArgumentException("Invalid schema, table, or column names.");
        }

        StringBuilder queryBuilder = new StringBuilder("SELECT ").append(columnNames)
                .append(" FROM ").append(schema).append(".").append(table);

        if (masterType != null) {
            if (lastDownloadDate != null) {
                queryBuilder.append(" WHERE LastModDate >= ?");
                params.add(lastDownloadDate);

                if ("V".equalsIgnoreCase(masterType)) {
                    queryBuilder.append(" AND VanID = ?");
                    params.add(vanID);
                } else if ("P".equalsIgnoreCase(masterType)) {
                    queryBuilder.append(" AND ProviderServiceMapID = ?");
                    params.add(psmID);
                }
            } else {
                queryBuilder.append(" WHERE ");
                if ("V".equalsIgnoreCase(masterType)) {
                    queryBuilder.append("VanID = ?");
                    params.add(vanID);
                } else if ("P".equalsIgnoreCase(masterType)) {
                    queryBuilder.append("ProviderServiceMapID = ?");
                    params.add(psmID);
                }
            }
        }

        try {
            // Safe dynamic SQL: All dynamic parts (table names, columns, etc.) are
            // validated or hardcoded.
            // Parameter values are bound safely using prepared statement placeholders (?).
            
            return jdbcTemplate.queryForList(queryBuilder.toString(), params.toArray());
        } catch (Exception e) {
            logger.error("Error fetching master data: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to fetch master data: " + e.getMessage(), e);
        }
    }

    public List<Map<String, Object>> getBatchForBenDetails(SyncUploadDataDigester digester,
            String whereClause, int limit, int offset) {
        jdbcTemplate = getJdbcTemplate();

        String schema = digester.getSchemaName();
        String table = digester.getTableName();
        String columnNames = digester.getServerColumns();

        if (!isValidSchemaName(schema) || !isValidTableName(table) || !isValidColumnNamesList(columnNames)) {
            throw new IllegalArgumentException("Invalid schema, table, or column names.");
        }
        // Safe dynamic SQL: Schema, table, and column names are validated against
        // predefined whitelists.
        // Only trusted values are used in the query string.
        // limit and offset are passed as parameters to prevent SQL injection.
        String query = String.format("SELECT %s FROM %s.%s %s LIMIT ? OFFSET ?", columnNames, schema, table,
                whereClause); // NOSONAR

            try {
                
                return jdbcTemplate.queryForList(query, limit, offset);
            } catch (Exception e) {
                logger.error("Error fetching batch details: {}", e.getMessage(), e);
                throw new RuntimeException("Failed to fetch batch data: " + e.getMessage(), e);
            }
        }
}