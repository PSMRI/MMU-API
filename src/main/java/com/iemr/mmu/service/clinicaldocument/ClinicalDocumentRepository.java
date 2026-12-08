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
package com.iemr.mmu.service.clinicaldocument;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/***
 * @purpose Persistence for camp clinical-document uploads. Documents are stored as ordinary
 *          db_iemr.tb_diagnostic_document rows with docsProcessed='N', so the existing
 *          DiagnosticDocumentPushServiceImpl later pushes them to S3 unchanged.
 *          external_order_id is the beneficiary's latest matching order (NULL when there is none);
 *          order_type is mapped from document_type ('CLINICAL' when no order type applies) and
 *          asset_type from the stored file (PRIMARY_CAPTURE image, REPORT PDF), the same values
 *          the device integration writes.
 */
@Repository
public class ClinicalDocumentRepository {

	public static final String ORDER_TYPE_CLINICAL = "CLINICAL";
	public static final String ASSET_TYPE_PRIMARY_CAPTURE = "PRIMARY_CAPTURE";
	public static final String ASSET_TYPE_REPORT = "REPORT";

	@Autowired
	private DataSource dataSource;

	private JdbcTemplate jdbcTemplate;

	JdbcTemplate getJdbcTemplate() {
		if (this.jdbcTemplate == null) {
			this.jdbcTemplate = new JdbcTemplate(dataSource);
		}
		return this.jdbcTemplate;
	}

	/*
	 * Finds a registered beneficiary by the public 12-digit Beneficiary ID (the ID the camp user
	 * searches with). Used to check they exist and to put their name, DOB and sex in the DICOM
	 * header. db_identity: m_beneficiaryregidmapping (BeneficiaryID, unique) -> i_beneficiarymapping
	 * (BenRegId) -> i_beneficiarydetails. The inner join skips IDs that are reserved but not yet
	 * given to anyone.
	 */
	private static final String BENEFICIARY_QUERY = "SELECT m.BenRegId AS BeneficiaryRegID, "
			+ "rg.BeneficiaryID AS BeneficiaryID, d.FirstName AS FirstName, d.MiddleName AS MiddleName, "
			+ "d.LastName AS LastName, d.DOB AS DOB, d.Gender AS Gender "
			+ "FROM db_identity.m_beneficiaryregidmapping rg "
			+ "JOIN db_identity.i_beneficiarymapping m ON m.BenRegId = rg.BenRegId AND m.Deleted = 0 "
			+ "LEFT JOIN db_identity.i_beneficiarydetails d ON d.BeneficiaryDetailsId = m.BenDetailsId "
			+ "AND (d.Deleted IS NULL OR d.Deleted = 0) WHERE rg.BeneficiaryID = ? LIMIT 1";

	/** @param beneficiaryID the public 12-digit Beneficiary ID */
	public Map<String, Object> findBeneficiary(Long beneficiaryID) {
		List<Map<String, Object>> rows = getJdbcTemplate().queryForList(BENEFICIARY_QUERY, beneficiaryID);
		return rows.isEmpty() ? null : rows.get(0);
	}

	/***
	 * @return the beneficiary's latest non-deleted diagnostic order of this order type
	 *         (id, external_order_id, status), or null if they have none. Orders are created by
	 *         the device integration (FLW-API) and keyed by the 12-digit Beneficiary ID.
	 */
	public Map<String, Object> findLatestOrder(Long beneficiaryID, String orderType) {
		List<Map<String, Object>> rows = getJdbcTemplate().queryForList(
				"SELECT id, external_order_id, status FROM db_iemr.tb_diagnostic_order "
						+ "WHERE beneficiary_id = ? AND order_type = ? AND external_order_id IS NOT NULL "
						+ "AND (deleted IS NULL OR deleted = 0) ORDER BY created_date DESC, id DESC LIMIT 1",
				beneficiaryID, orderType);
		return rows.isEmpty() ? null : rows.get(0);
	}

	/***
	 * @return the non-deleted diagnostic order with this primary key (id, beneficiary_id,
	 *         order_type, external_order_id, status), or null. The app shows this id as the
	 *         beneficiary's tokenId (FLW-API getBeneficiaryData), and the uploader receives it
	 *         instead of the Beneficiary ID.
	 */
	public Map<String, Object> findOrderById(Long orderId) {
		List<Map<String, Object>> rows = getJdbcTemplate().queryForList(
				"SELECT id, beneficiary_id, order_type, external_order_id, status FROM db_iemr.tb_diagnostic_order "
						+ "WHERE id = ? AND (deleted IS NULL OR deleted = 0)",
				orderId);
		return rows.isEmpty() ? null : rows.get(0);
	}

	// ------------------------------------------------------------------ documents

	public static final class NewDocument {
		// The public 12-digit Beneficiary ID (m_beneficiaryregidmapping.BeneficiaryID), not BenRegId:
		// beneficiary_id holds the Beneficiary ID in every FLW/device row, and the S3 key and the
		// download API are keyed on it.
		Long beneficiaryID;
		// The beneficiary's latest matching tb_diagnostic_order.external_order_id, or NULL.
		// diagnostic_order_id stays NULL: since V103 documents link to orders only by
		// external_order_id, because per-van order ids collide on central.
		String externalOrderId;
		String documentType;
		// Mapped from documentType (XRAY_CHEST/CAD -> XRAY_CHEST, MTB_REPORT -> MTB, ...); NULL means
		// CLINICAL (no order type applies).
		String orderType;
		// PRIMARY_CAPTURE for the image itself (DICOM, or JPEG/PNG converted to DICOM), REPORT for a PDF,
		// matching the rows the device integration writes.
		String assetType;
		String storedFileName;
		String storedPath;
		String sha256Hash;
		String contentType;
		String originalFileName;
		String createdBy;
		Integer vanID;
		Integer parkingPlaceID;
		// X-ray details from the uploader (columns added by V148). NULL when not sent.
		String bodyPart;
		String clinicalNotes;
	}

	/***
	 * @return the new row id. VanSerialNo is set to the id, as every other van-created synced
	 *         row is, so the generic van-to-server sync can key it.
	 */
	@Transactional
	public Long insertDocument(NewDocument doc) {
		String sql = "INSERT INTO db_iemr.tb_diagnostic_document (diagnostic_order_id, external_order_id, "
				+ "beneficiary_id, order_type, document_type, epoch_time, stored_file_name, stored_path, sha256_hash, "
				+ "content_type, original_file_name, created_by, created_date, last_mod_date, deleted, vanID, "
				+ "parkingPlaceID, processed, body_part, clinical_notes, asset_type) "
				+ "VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW(), 0, ?, ?, 'N', ?, ?, ?)";
		// docsProcessed is deliberately not set: V107 adds it with DEFAULT 'N' (= pending S3 push),
		// and leaving it out keeps uploads working on databases that have not run V107 yet.
		KeyHolder keyHolder = new GeneratedKeyHolder();
		getJdbcTemplate().update(connection -> {
			PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
			int i = 1;
			ps.setString(i++, doc.externalOrderId);
			ps.setLong(i++, doc.beneficiaryID);
			ps.setString(i++, doc.orderType != null ? doc.orderType : ORDER_TYPE_CLINICAL);
			ps.setString(i++, doc.documentType);
			ps.setLong(i++, System.currentTimeMillis());
			ps.setString(i++, doc.storedFileName);
			ps.setString(i++, doc.storedPath);
			ps.setString(i++, doc.sha256Hash);
			ps.setString(i++, doc.contentType);
			ps.setString(i++, doc.originalFileName);
			ps.setString(i++, doc.createdBy);
			ps.setObject(i++, doc.vanID);
			ps.setObject(i++, doc.parkingPlaceID);
			ps.setString(i++, doc.bodyPart);
			ps.setString(i++, doc.clinicalNotes);
			ps.setString(i, doc.assetType);
			return ps;
		}, keyHolder);
		Number key = keyHolder.getKey();
		if (key == null) {
			throw new IllegalStateException("No id generated for tb_diagnostic_document insert");
		}
		Long id = key.longValue();
		getJdbcTemplate().update("UPDATE db_iemr.tb_diagnostic_document SET vanSerialNo = id WHERE id = ?", id);
		return id;
	}

	/** @param beneficiaryID the public Beneficiary ID stored in beneficiary_id */
	public List<Map<String, Object>> findDocumentsByBeneficiary(Long beneficiaryID) {
		// SELECT * so the S3-sync columns (docsProcessed, docSyncedDate - added by V107) are
		// returned when present and simply absent otherwise, instead of failing the query.
		String sql = "SELECT * FROM db_iemr.tb_diagnostic_document "
				+ "WHERE beneficiary_id = ? AND deleted = 0 ORDER BY created_date DESC, id DESC";
		return getJdbcTemplate().queryForList(sql, beneficiaryID);
	}

	/** Used by a retried chunked-upload complete to find the row an earlier attempt already inserted. */
	public Map<String, Object> findDocumentByStoredFileName(Long beneficiaryID, String storedFileName) {
		List<Map<String, Object>> rows = getJdbcTemplate().queryForList(
				"SELECT id, external_order_id, order_type, document_type, asset_type, content_type, sha256_hash, "
						+ "original_file_name FROM db_iemr.tb_diagnostic_document "
						+ "WHERE beneficiary_id = ? AND stored_file_name = ? AND deleted = 0 ORDER BY id LIMIT 1",
				beneficiaryID, storedFileName);
		return rows.isEmpty() ? null : rows.get(0);
	}

	public Map<String, Object> findDocument(Long id) {
		List<Map<String, Object>> rows = getJdbcTemplate().queryForList(
				"SELECT id, beneficiary_id, stored_file_name, stored_path, content_type, original_file_name "
						+ "FROM db_iemr.tb_diagnostic_document WHERE id = ? AND deleted = 0",
				id);
		return rows.isEmpty() ? null : rows.get(0);
	}
}
