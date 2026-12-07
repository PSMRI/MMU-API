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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.iemr.mmu.service.clinicaldocument.DicomUtil.FileType;
import com.iemr.mmu.utils.CryptoUtil;

/***
 * @purpose Camp clinical-document upload (FR-17/18/20/21): pick a beneficiary, upload one or
 *          more files for them, store each on the van's local disk.
 *          <p>
 *          Each file is validated by content, JPEG/PNG are converted to DICOM Secondary
 *          Capture (Beneficiary ID + study details in the header), then saved exactly the way
 *          FLW-API saves diagnostic documents - base64(gzip(bytes)) encrypted with
 *          {@link CryptoUtil}, as "&lt;uuid&gt;.gz.enc" under
 *          diagnostic.documents.storage-root - with a tb_diagnostic_document row at
 *          docsProcessed='N'. That makes the existing /diagnostic-documents-to-server push
 *          carry these files to S3 with no changes on its side.
 */
@Service
public class ClinicalDocumentService {

	private static final Logger logger = LoggerFactory.getLogger(ClinicalDocumentService.class);

	static final String DEFAULT_DOCUMENT_TYPE = "CLINICAL_DOC";
	static final String STORED_FILE_SUFFIX = ".gz.enc";
	private static final String STORAGE_SUBDIRECTORY = "clinical";
	private static final int MAX_DOCUMENT_TYPE_LENGTH = 30;
	private static final int MAX_ORIGINAL_FILE_NAME_LENGTH = 255;
	// Column sizes from V148; longer values are cut so an upload never fails on length.
	private static final int MAX_BODY_PART_LENGTH = 100;
	private static final DateTimeFormatter DAY_FOLDER = DateTimeFormatter.ofPattern("yyyyMMdd");

	@Value("${diagnostic.documents.storage-root}")
	private String storageRoot;

	@Value("${clinical.documents.max-file-size-bytes:52428800}")
	private long maxFileSizeBytes;

	@Value("${clinical.documents.max-files-per-upload:20}")
	private int maxFilesPerUpload;

	@Value("${clinical.documents.max-files-per-bulk-upload:100}")
	private int maxFilesPerBulkUpload;

	@Autowired
	private ClinicalDocumentRepository repository;

	@Autowired
	private CryptoUtil cryptoUtil;

	/***
	 * @purpose Upload request metadata shared by every file of one upload.
	 */
	public static final class UploadRequest {
		public Long beneficiaryID; // public 12-digit Beneficiary ID
		// tb_diagnostic_order.id shown in the app as tokenId; when sent, the Beneficiary ID and the
		// linked order are taken from that order row (beneficiaryID may then be left out)
		public Long tokenId;
		public String documentType;
		public String bodyPart;
		public String clinicalNotes;
		public Integer vanID;
		public Integer parkingPlaceID;
		public String createdBy;
	}

	/***
	 * @purpose One beneficiary of a bulk upload with their own files, sent as indexed form-data keys
	 *          (uploads[0].tokenId, uploads[0].files, ...). Getters/setters so Spring can bind it.
	 */
	@lombok.Data
	public static class BulkItem {
		private Long tokenId; // tb_diagnostic_order.id shown in the app
		private Long beneficiaryID; // 12-digit Beneficiary ID, when no tokenId is sent
		private String documentType;
		private String bodyPart;
		private String clinicalNotes;
		private List<MultipartFile> files;
	}

	/***
	 * @purpose Bulk upload request: one item per beneficiary, plus the fields shared by all of them.
	 */
	@lombok.Data
	public static class BulkUploadRequest {
		private List<BulkItem> uploads;
		private Integer vanID;
		private Integer parkingPlaceID;
		private String createdBy;
	}

	/***
	 * @purpose Decrypted content of one stored document, for viewing/downloading.
	 */
	public static final class DocumentContent {
		public final byte[] bytes;
		public final String contentType;
		public final String fileName;

		DocumentContent(byte[] bytes, String contentType, String fileName) {
			this.bytes = bytes;
			this.contentType = contentType;
			this.fileName = fileName;
		}
	}

	// ------------------------------------------------------------------ upload

	/***
	 * @return a per-file report; one bad file never fails the others. Throws
	 *         IllegalArgumentException only for request-level problems (missing fields, no
	 *         files, unknown beneficiary).
	 */
	public Map<String, Object> uploadDocuments(UploadRequest request, List<MultipartFile> files) {
		cryptoUtil.checkCanEncrypt();
		validateRequest(request);
		if (files == null || files.isEmpty()) {
			throw new IllegalArgumentException("At least one file is required");
		}
		validateFileCount(files.size());
		UploadContext ctx = prepare(request, DicomUtil.newUid(), DicomUtil.newUid(), LocalDateTime.now());

		List<Map<String, Object>> results = new ArrayList<>();
		int succeeded = 0;
		int instanceNumber = 0;
		for (MultipartFile file : files) {
			String originalName = cleanFileName(file.getOriginalFilename());
			instanceNumber++;
			Map<String, Object> result;
			try {
				if (file.isEmpty()) {
					// No filename + no bytes = the client sent a text field or could not read the file.
					throw new IllegalArgumentException(file.getOriginalFilename() == null
							|| file.getOriginalFilename().isBlank()
									? "No file received in this 'files' part (send it as a file, not text; check the client can read the file)"
									: "File is empty");
				}
				checkSize(file.getSize());
				result = saveOne(originalName, file.getBytes(), ctx, instanceNumber);
				succeeded++;
			} catch (IOException | RuntimeException e) {
				result = failure(originalName, describeFailure(e, originalName, request.beneficiaryID));
			}
			results.add(result);
		}

		Map<String, Object> response = ctx.summary();
		response.put("totalFiles", files.size());
		response.put("succeeded", succeeded);
		response.put("failed", files.size() - succeeded);
		response.put("files", results);
		return response;
	}

	/***
	 * @purpose Uploads files for several beneficiaries in one request: one item per beneficiary
	 *          (uploads[i].tokenId or uploads[i].beneficiaryID, optional documentType / bodyPart /
	 *          clinicalNotes, and uploads[i].files). Each item goes through {@link #uploadDocuments}, so
	 *          it becomes one DICOM study with the same checks and storage as a single upload, and
	 *          succeeds or fails on its own: an unknown tokenId fails only that item's files.
	 * @return totals plus one result per item (the single-upload response, or its error)
	 */
	public Map<String, Object> bulkUpload(BulkUploadRequest request) {
		cryptoUtil.checkCanEncrypt(); // a server set-up problem fails the whole request, not each item
		if (request == null || request.getUploads() == null || request.getUploads().isEmpty()) {
			throw new IllegalArgumentException("At least one item is required in uploads");
		}
		if (request.getVanID() == null) {
			throw new IllegalArgumentException("vanID is required");
		}
		if (request.getCreatedBy() == null || request.getCreatedBy().isBlank()) {
			throw new IllegalArgumentException("createdBy is required");
		}
		List<BulkItem> items = request.getUploads();
		int totalFiles = 0;
		for (int i = 0; i < items.size(); i++) {
			BulkItem item = items.get(i);
			if (item == null) {
				throw new IllegalArgumentException("uploads[" + i + "] is missing");
			}
			if (item.getTokenId() == null && item.getBeneficiaryID() == null) {
				throw new IllegalArgumentException("uploads[" + i + "] needs a tokenId or beneficiaryID");
			}
			if (item.getFiles() == null || item.getFiles().isEmpty()) {
				throw new IllegalArgumentException("uploads[" + i + "] needs at least one file");
			}
			totalFiles += item.getFiles().size();
		}
		if (totalFiles > maxFilesPerBulkUpload) {
			throw new IllegalArgumentException(
					"At most " + maxFilesPerBulkUpload + " files can be uploaded in one bulk upload");
		}

		List<Map<String, Object>> results = new ArrayList<>();
		int succeeded = 0;
		int failed = 0;
		for (int i = 0; i < items.size(); i++) {
			BulkItem item = items.get(i);
			UploadRequest single = new UploadRequest();
			single.tokenId = item.getTokenId();
			single.beneficiaryID = item.getBeneficiaryID();
			single.documentType = item.getDocumentType();
			single.bodyPart = item.getBodyPart();
			single.clinicalNotes = item.getClinicalNotes();
			single.vanID = request.getVanID();
			single.parkingPlaceID = request.getParkingPlaceID();
			single.createdBy = request.getCreatedBy();

			Map<String, Object> result;
			try {
				result = uploadDocuments(single, item.getFiles());
				succeeded += (Integer) result.get("succeeded");
				failed += (Integer) result.get("failed");
			} catch (IllegalArgumentException e) {
				// Request-level problem for this beneficiary only (unknown tokenId, too many files, ...).
				logger.warn("Bulk upload item {} rejected (tokenId={}, beneficiaryID={}): {}", i, item.getTokenId(),
						item.getBeneficiaryID(), e.getMessage());
				result = new LinkedHashMap<>();
				result.put("tokenId", item.getTokenId());
				result.put("beneficiaryID", single.beneficiaryID);
				result.put("error", e.getMessage());
				result.put("totalFiles", item.getFiles().size());
				result.put("succeeded", 0);
				result.put("failed", item.getFiles().size());
				List<Map<String, Object>> fileResults = new ArrayList<>();
				for (MultipartFile f : item.getFiles()) {
					fileResults.add(failure(cleanFileName(f.getOriginalFilename()), e.getMessage()));
				}
				result.put("files", fileResults);
				failed += item.getFiles().size();
			}
			Map<String, Object> withIndex = new LinkedHashMap<>();
			withIndex.put("index", i);
			withIndex.putAll(result);
			results.add(withIndex);
		}

		Map<String, Object> response = new LinkedHashMap<>();
		response.put("totalItems", items.size());
		response.put("totalFiles", totalFiles);
		response.put("succeeded", succeeded);
		response.put("failed", failed);
		response.put("results", results);
		return response;
	}

	/***
	 * @purpose Everything one upload batch shares: the beneficiary, the linked order and the
	 *          DICOM study all of its files belong to.
	 */
	static final class UploadContext {
		UploadRequest request;
		Map<String, Object> beneficiary;
		String beneficiaryID;
		String documentType;
		String orderType;
		String externalOrderId;
		Object orderStatus;
		DicomUtil.StudyInfo study;

		Map<String, Object> summary() {
			Map<String, Object> response = new LinkedHashMap<>();
			response.put("tokenId", request.tokenId);
			response.put("beneficiaryID", request.beneficiaryID);
			response.put("beneficiaryRegID", beneficiary.get("BeneficiaryRegID"));
			response.put("documentType", documentType);
			response.put("orderType", orderType);
			response.put("externalOrderId", externalOrderId);
			response.put("orderStatus", orderStatus);
			response.put("studyInstanceUID", study.studyInstanceUid);
			return response;
		}
	}

	/***
	 * @purpose Looks up the beneficiary and their latest order and builds the DICOM study for
	 *          one upload batch. The UIDs and study time are passed in so a chunked upload can
	 *          rebuild the same study for each file it completes.
	 */
	UploadContext prepare(UploadRequest request, String studyInstanceUid, String seriesInstanceUid,
			LocalDateTime studyDateTime) {
		Map<String, Object> beneficiary = repository.findBeneficiary(request.beneficiaryID);
		if (beneficiary == null) {
			throw new IllegalArgumentException("Beneficiary not found: " + request.beneficiaryID);
		}
		UploadContext ctx = new UploadContext();
		ctx.request = request;
		ctx.beneficiary = beneficiary;
		ctx.beneficiaryID = request.beneficiaryID.toString();
		ctx.documentType = normaliseDocumentType(request.documentType);
		// Link every file of this upload to an order of the matching type: the order the tokenId
		// names when one was sent, otherwise the beneficiary's latest order of that type
		// (e.g. XRAY -> latest XRAY_CHEST order). No order: the files are saved unlinked.
		ctx.orderType = orderTypeFor(ctx.documentType);
		Map<String, Object> order;
		if (request.tokenId != null) {
			order = tokenOrder(request.tokenId, ctx.orderType);
			if (ctx.orderType == null && order.get("order_type") != null) {
				ctx.orderType = order.get("order_type").toString(); // no documentType sent: the token's order decides
			}
		} else {
			order = ctx.orderType != null ? repository.findLatestOrder(request.beneficiaryID, ctx.orderType) : null;
		}
		ctx.externalOrderId = order != null ? (String) order.get("external_order_id") : null;
		ctx.orderStatus = order != null ? order.get("status") : null;

		// All files of one upload become one DICOM study/series, instance numbers 1..n.
		// bodyPart arrives as one value ("Chest PA"); DICOM keeps body part and view in separate
		// tags, so the header gets them split while the DB keeps the value as sent.
		String[] bodyAndView = splitBodyPartAndView(request.bodyPart);
		String bodyPartText = trimToNull(request.bodyPart, Integer.MAX_VALUE);
		ctx.study = new DicomUtil.StudyInfo(ctx.beneficiaryID, dicomPersonName(beneficiary),
				toLocalDate(beneficiary.get("DOB")), dicomSex(beneficiary.get("Gender")), bodyAndView[0],
				bodyAndView[1], bodyPartText != null ? ctx.documentType + " " + bodyPartText : ctx.documentType,
				request.clinicalNotes, studyInstanceUid, seriesInstanceUid, studyDateTime);
		return ctx;
	}

	/** Logs a per-file failure and returns the message to show for it. */
	String describeFailure(Exception e, String fileName, Long beneficiaryID) {
		if (e instanceof IllegalArgumentException) {
			logger.warn("Rejected clinical document {} for beneficiaryID={}: {}", fileName, beneficiaryID,
					e.getMessage());
			return e.getMessage();
		}
		if (e instanceof IOException) {
			logger.error("Could not save clinical document {} for beneficiaryID={} under storage root '{}'", fileName,
					beneficiaryID, storageRoot, e);
			return e.getMessage();
		}
		logger.error("Unexpected error saving clinical document {} for beneficiaryID={}", fileName, beneficiaryID, e);
		return "Could not save file";
	}

	void validateRequest(UploadRequest request) {
		if (request != null && request.tokenId != null) {
			resolveTokenId(request);
		}
		if (request == null || request.beneficiaryID == null) {
			throw new IllegalArgumentException("tokenId or beneficiaryID is required");
		}
		if (request.vanID == null) {
			throw new IllegalArgumentException("vanID is required");
		}
		if (request.createdBy == null || request.createdBy.isBlank()) {
			throw new IllegalArgumentException("createdBy is required");
		}
	}

	/***
	 * @purpose Fills request.beneficiaryID from the order the tokenId names (tb_diagnostic_order.id),
	 *          so the rest of the upload runs on the Beneficiary ID as before. Rejects a tokenId with
	 *          no order, an order with no beneficiary, and a beneficiaryID sent alongside that is not
	 *          the order's.
	 */
	void resolveTokenId(UploadRequest request) {
		Map<String, Object> order = tokenOrder(request.tokenId, orderTypeFor(normaliseDocumentType(request.documentType)));
		Object benId = order.get("beneficiary_id");
		if (benId == null) {
			throw new IllegalArgumentException("tokenId " + request.tokenId + " has no beneficiary");
		}
		Long orderBeneficiaryID = ((Number) benId).longValue();
		if (request.beneficiaryID != null && !request.beneficiaryID.equals(orderBeneficiaryID)) {
			throw new IllegalArgumentException("tokenId " + request.tokenId + " belongs to beneficiaryID "
					+ orderBeneficiaryID + ", not " + request.beneficiaryID);
		}
		request.beneficiaryID = orderBeneficiaryID;
	}

	/***
	 * @return the order the tokenId names; throws when there is none or when its order type is not
	 *         the one this document type belongs to (e.g. a TrueNat token on an X-ray upload).
	 */
	private Map<String, Object> tokenOrder(Long tokenId, String expectedOrderType) {
		Map<String, Object> order = repository.findOrderById(tokenId);
		if (order == null) {
			throw new IllegalArgumentException("Invalid tokenId: " + tokenId);
		}
		Object orderType = order.get("order_type");
		if (expectedOrderType != null && orderType != null && !expectedOrderType.equals(orderType.toString())) {
			throw new IllegalArgumentException("tokenId " + tokenId + " is a " + orderType + " order, not "
					+ expectedOrderType);
		}
		return order;
	}

	void validateFileCount(int count) {
		if (count > maxFilesPerUpload) {
			throw new IllegalArgumentException("At most " + maxFilesPerUpload + " files can be uploaded at once");
		}
	}

	void checkSize(long sizeBytes) {
		if (sizeBytes > maxFileSizeBytes) {
			throw new IllegalArgumentException("File exceeds the maximum size of " + (maxFileSizeBytes / (1024 * 1024))
					+ " MB");
		}
	}

	/***
	 * @purpose Largest content stored on disk (before gzip), shared by upload and download. A JPEG/PNG is
	 *          stored as uncompressed DICOM, so a small, highly compressible image can grow to
	 *          {@link DicomUtil#MAX_SECONDARY_CAPTURE_BYTES}; DICOM and PDF are stored as uploaded, up to
	 *          maxFileSizeBytes.
	 */
	long maxStoredContentBytes() {
		return Math.max(Math.max(maxFileSizeBytes, 1), DicomUtil.MAX_SECONDARY_CAPTURE_BYTES);
	}

	private void checkStoredSize(long sizeBytes) {
		if (sizeBytes > maxStoredContentBytes()) {
			throw new IllegalArgumentException("Converted document is too large to store");
		}
	}

	/***
	 * @return the SUCCESS result of the document already saved under storedFileId for this beneficiary
	 *         (see {@link #saveOne(String, byte[], UploadContext, int, String)}), or null if none
	 */
	Map<String, Object> findSavedDocument(Long beneficiaryID, String storedFileId) {
		Map<String, Object> row = repository.findDocumentByStoredFileName(beneficiaryID,
				storedFileId + STORED_FILE_SUFFIX);
		if (row == null || !(row.get("id") instanceof Number)) {
			return null;
		}
		String originalName = (String) row.get("original_file_name");
		String contentType = (String) row.get("content_type");
		String lowerName = originalName == null ? "" : originalName.toLowerCase(Locale.ROOT);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("status", "SUCCESS");
		result.put("documentId", ((Number) row.get("id")).longValue());
		result.put("originalFileName", originalName);
		result.put("contentType", contentType);
		result.put("documentType", row.get("document_type"));
		result.put("orderType", row.get("order_type"));
		result.put("assetType", row.get("asset_type"));
		result.put("externalOrderId", row.get("external_order_id"));
		result.put("convertedToDicom", DicomUtil.DICOM_CONTENT_TYPE.equals(contentType)
				&& (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") || lowerName.endsWith(".png")));
		result.put("sha256Hash", row.get("sha256_hash"));
		return result;
	}

	/** Drops any client-side directory part of an uploaded file name. */
	static String cleanFileName(String name) {
		if (name == null || name.isBlank()) {
			return "file";
		}
		String base = name.replace('\\', '/');
		base = base.substring(base.lastIndexOf('/') + 1);
		return base.isBlank() ? "file" : base;
	}

	/** Validates (by content), converts if needed, encrypts to disk and inserts the row for one file. */
	Map<String, Object> saveOne(String originalName, byte[] original, UploadContext ctx, int instanceNumber)
			throws IOException {
		return saveOne(originalName, original, ctx, instanceNumber, UUID.randomUUID().toString());
	}

	/***
	 * @param storedFileId base of the stored file name ("&lt;storedFileId&gt;.gz.enc"); the chunked upload
	 *                     passes one derived from its session and file, so a retry can find this row with
	 *                     {@link #findSavedDocument}
	 */
	Map<String, Object> saveOne(String originalName, byte[] original, UploadContext ctx, int instanceNumber,
			String storedFileId) throws IOException {
		if (original.length == 0) {
			throw new IllegalArgumentException("File is empty");
		}
		checkSize(original.length);
		UploadRequest request = ctx.request;
		String beneficiaryID = ctx.beneficiaryID;
		DicomUtil.StudyInfo study = ctx.study;
		FileType type = DicomUtil.detect(original);
		checkExtensionMatches(originalName, type);

		byte[] stored;
		String contentType;
		boolean converted = false;
		switch (type) {
		case DICOM:
			// Strict check (product decision 2026-11-26): a DICOM whose Patient ID is not the
			// selected Beneficiary ID is rejected before anything is written to disk or the DB.
			// Disabled for now (2026-12-07): uploads are linked by tokenId, and the X-ray machines'
			// DICOM Patient IDs do not carry the Beneficiary ID yet. Uncomment to enforce it again.
			// String patientId = DicomUtil.readPatientId(original);
			// if (patientId == null || patientId.isBlank()) {
			// 	throw new IllegalArgumentException("DICOM Patient ID could not be read, so it cannot be matched with "
			// 			+ "Beneficiary ID '" + beneficiaryID + "'; file not saved");
			// }
			// if (!patientId.trim().equals(beneficiaryID)) {
			// 	throw new IllegalArgumentException("DICOM Patient ID '" + patientId.trim()
			// 			+ "' does not match Beneficiary ID '" + beneficiaryID + "'; file not saved");
			// }
			stored = original;
			contentType = DicomUtil.DICOM_CONTENT_TYPE;
			break;
		case JPEG:
		case PNG:
			stored = DicomUtil.toSecondaryCapture(original, study, instanceNumber);
			contentType = DicomUtil.DICOM_CONTENT_TYPE;
			converted = true;
			break;
		case PDF:
			stored = original;
			contentType = "application/pdf";
			break;
		default:
			throw new IllegalArgumentException("Unsupported file type; allowed: DICOM (.dcm), JPEG, PNG, PDF");
		}

		checkStoredSize(stored.length);
		String sha256 = sha256Hex(stored);
		String storedFileName = storedFileId + STORED_FILE_SUFFIX;
		String storedPath = STORAGE_SUBDIRECTORY + "/" + request.vanID + "/" + LocalDate.now().format(DAY_FOLDER) + "/"
				+ storedFileName;
		Path target = writeEncrypted(storedPath, stored);

		ClinicalDocumentRepository.NewDocument row = new ClinicalDocumentRepository.NewDocument();
		row.beneficiaryID = Long.valueOf(beneficiaryID);
		row.externalOrderId = ctx.externalOrderId;
		row.documentType = ctx.documentType;
		row.orderType = ctx.orderType;
		row.assetType = type == FileType.PDF ? ClinicalDocumentRepository.ASSET_TYPE_REPORT
				: ClinicalDocumentRepository.ASSET_TYPE_PRIMARY_CAPTURE;
		row.storedFileName = storedFileName;
		row.storedPath = storedPath;
		row.sha256Hash = sha256;
		row.contentType = contentType;
		row.originalFileName = truncate(originalName, MAX_ORIGINAL_FILE_NAME_LENGTH);
		row.createdBy = request.createdBy;
		row.vanID = request.vanID;
		row.parkingPlaceID = request.parkingPlaceID;
		row.bodyPart = trimToNull(request.bodyPart, MAX_BODY_PART_LENGTH);
		row.clinicalNotes = trimToNull(request.clinicalNotes, Integer.MAX_VALUE);
		Long documentId;
		try {
			documentId = repository.insertDocument(row);
		} catch (RuntimeException e) {
			Files.deleteIfExists(target); // don't leave an orphan file with no row
			throw e;
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("status", "SUCCESS");
		result.put("documentId", documentId);
		result.put("originalFileName", originalName);
		result.put("contentType", contentType);
		result.put("documentType", row.documentType);
		result.put("orderType", row.orderType != null ? row.orderType : ClinicalDocumentRepository.ORDER_TYPE_CLINICAL);
		result.put("assetType", row.assetType);
		result.put("externalOrderId", row.externalOrderId);
		result.put("convertedToDicom", converted);
		result.put("sizeBytes", stored.length);
		result.put("sha256Hash", sha256);
		return result;
	}

	private static void checkExtensionMatches(String fileName, FileType type) {
		int dot = fileName.lastIndexOf('.');
		if (dot < 0 || dot == fileName.length() - 1) {
			return; // devices often export DICOM without an extension; content decides
		}
		String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
		FileType expected;
		switch (extension) {
		case "dcm":
		case "dicom":
			expected = FileType.DICOM;
			break;
		case "jpg":
		case "jpeg":
			expected = FileType.JPEG;
			break;
		case "png":
			expected = FileType.PNG;
			break;
		case "pdf":
			expected = FileType.PDF;
			break;
		default:
			throw new IllegalArgumentException("Unsupported file extension '." + extension
					+ "'; allowed: .dcm, .jpg, .jpeg, .png, .pdf");
		}
		if (expected != type) {
			throw new IllegalArgumentException("File content does not match its '." + extension + "' extension");
		}
	}

	/***
	 * @purpose Same on-disk format as FLW-API's diagnostic documents: encrypt(base64(gzip)).
	 *          Written to a temp file then moved, so a crash never leaves a half-written file
	 *          that the push would later fail to decrypt.
	 */
	private Path writeEncrypted(String storedPath, byte[] content) throws IOException {
		String encrypted = cryptoUtil.encrypt(Base64.getEncoder().encodeToString(gzip(content)));
		if (encrypted == null) {
			throw new IOException("Encryption failed");
		}
		Path target = resolveInsideStorageRoot(storedPath);
		Files.createDirectories(target.getParent());
		Path temp = Files.createTempFile(target.getParent(), "upload-", ".tmp");
		try {
			Files.write(temp, encrypted.getBytes(StandardCharsets.UTF_8));
			Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(temp);
		}
		return target;
	}

	// ------------------------------------------------------------------ listing / viewing

	/** @param beneficiaryID the public 12-digit Beneficiary ID */
	public List<Map<String, Object>> listDocuments(Long beneficiaryID) {
		if (beneficiaryID == null) {
			throw new IllegalArgumentException("beneficiaryID is required");
		}
		List<Map<String, Object>> documents = new ArrayList<>();
		for (Map<String, Object> row : repository.findDocumentsByBeneficiary(beneficiaryID)) {
			Map<String, Object> doc = new LinkedHashMap<>();
			doc.put("documentId", row.get("id"));
			doc.put("beneficiaryID", row.get("beneficiary_id"));
			doc.put("externalOrderId", row.get("external_order_id"));
			doc.put("orderType", row.get("order_type"));
			doc.put("documentType", row.get("document_type"));
			doc.put("assetType", row.get("asset_type"));
			doc.put("originalFileName", row.get("original_file_name"));
			doc.put("contentType", row.get("content_type"));
			doc.put("bodyPart", row.get("body_part"));
			doc.put("clinicalNotes", row.get("clinical_notes"));
			doc.put("createdBy", row.get("created_by"));
			doc.put("createdDate", row.get("created_date") != null ? row.get("created_date").toString() : null);
			doc.put("syncStatus", syncStatus(row.get("docsProcessed")));
			doc.put("syncedDate", row.get("docSyncedDate") != null ? row.get("docSyncedDate").toString() : null);
			documents.add(doc);
		}
		return documents;
	}

	/***
	 * @return the decrypted file, or null if no such (non-deleted) document exists
	 * @throws IOException if the row exists but its file is not on this machine's disk (e.g.
	 *                     a document uploaded on another van)
	 */
	public DocumentContent getDocumentContent(Long documentId) throws IOException {
		Map<String, Object> row = repository.findDocument(documentId);
		if (row == null) {
			return null;
		}
		String storedPath = (String) row.get("stored_path");
		if (storedPath == null) {
			throw new IOException("Document has no stored file");
		}
		Path path = resolveInsideStorageRoot(storedPath);
		if (!Files.isRegularFile(path)) {
			throw new IOException("Document file is not available on this device");
		}
		String decrypted = cryptoUtil.decrypt(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
		if (decrypted == null) {
			throw new IOException("Document file could not be decrypted");
		}
		byte[] bytes = Base64.getDecoder().decode(decrypted);
		if (storedPath.endsWith(STORED_FILE_SUFFIX)) {
			bytes = gunzip(bytes);
		}
		String contentType = row.get("content_type") != null ? (String) row.get("content_type")
				: "application/octet-stream";
		return new DocumentContent(bytes, contentType, downloadName(row, contentType));
	}

	private static String downloadName(Map<String, Object> row, String contentType) {
		String original = (String) row.get("original_file_name");
		String base = original != null && !original.isBlank() ? original : "document-" + row.get("id");
		// A converted JPEG/PNG is now a DICOM file - give it a name that says so.
		if (DicomUtil.DICOM_CONTENT_TYPE.equals(contentType) && !base.toLowerCase(Locale.ROOT).endsWith(".dcm")) {
			int dot = base.lastIndexOf('.');
			base = (dot > 0 ? base.substring(0, dot) : base) + ".dcm";
		}
		return base;
	}

	// ------------------------------------------------------------------ helpers

	Path resolveInsideStorageRoot(String storedPath) throws IOException {
		Path root = Paths.get(storageRoot).toAbsolutePath().normalize();
		Path resolved = root.resolve(storedPath).normalize();
		if (!resolved.startsWith(root)) {
			throw new IOException("Stored path escapes the storage root");
		}
		return resolved;
	}

	static String normaliseDocumentType(String documentType) {
		if (documentType == null || documentType.isBlank()) {
			return DEFAULT_DOCUMENT_TYPE;
		}
		String normalised = documentType.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
		return truncate(normalised, MAX_DOCUMENT_TYPE_LENGTH);
	}

	private static String syncStatus(Object docsProcessed) {
		String flag = docsProcessed != null ? docsProcessed.toString() : "N";
		switch (flag) {
		case "P":
			return "UPLOADED_TO_CLOUD";
		case "F":
			return "SYNC_FAILED";
		default:
			return "SAVED_ON_DEVICE";
		}
	}

	static Map<String, Object> failure(String fileName, String error) {
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("status", "FAILED");
		result.put("originalFileName", fileName);
		result.put("error", error);
		return result;
	}

	/** DICOM PN: Family^Given^Middle. */
	private static String dicomPersonName(Map<String, Object> row) {
		return String.join("^", nonNull(row.get("LastName")), nonNull(row.get("FirstName")),
				nonNull(row.get("MiddleName"))).replaceAll("\\^+$", "");
	}

	private static String nonNull(Object value) {
		return value == null ? "" : value.toString().trim().replace("^", " ");
	}

	/**
	 * DICOM (0010,0040) from db_identity.i_beneficiarydetails.Gender, which holds readable text
	 * ("Male", "Female", "Transgender"). Unknown or blank stays empty (type-2 attribute).
	 */
	static String dicomSex(Object gender) {
		if (gender == null) {
			return "";
		}
		String value = gender.toString().trim().toLowerCase(Locale.ROOT);
		if (value.equals("male") || value.equals("m")) {
			return "M";
		}
		if (value.equals("female") || value.equals("f")) {
			return "F";
		}
		return value.isEmpty() ? "" : "O";
	}

	private static LocalDate toLocalDate(Object value) {
		if (value instanceof Timestamp) {
			return ((Timestamp) value).toLocalDateTime().toLocalDate();
		}
		if (value instanceof Date) {
			return ((Date) value).toLocalDate();
		}
		if (value instanceof LocalDateTime) {
			return ((LocalDateTime) value).toLocalDate();
		}
		if (value instanceof LocalDate) {
			return (LocalDate) value;
		}
		return null;
	}

	/***
	 * @return the tb_diagnostic_order.order_type whose documents this document type belongs to
	 *         (as the device integration links them: XRAY_CHEST orders carry XRAY_CHEST + CAD,
	 *         MTB orders carry MTB_REPORT, ...), or null when no order type applies.
	 */
	static String orderTypeFor(String documentType) {
		if (documentType == null) {
			return null;
		}
		switch (documentType) {
		case "XRAY":
		case "XRAY_CHEST":
		case "CXR":
		case "CHEST_XRAY":
		case "CAD":
			return "XRAY_CHEST";
		case "MTB":
		case "MTB_REPORT":
			return "MTB";
		case "MTB_PLUS":
		case "MTB_PLUS_REPORT":
			return "MTB_PLUS";
		case "MDR_RIF":
		case "MDR_RIF_REPORT":
			return "MDR_RIF";
		default:
			return null;
		}
	}

	private static final java.util.Set<String> VIEW_POSITIONS = java.util.Set.of("PA", "AP", "LAT", "LATERAL", "LL",
			"RL", "OBLIQUE", "OBL", "LAO", "RAO", "LPO", "RPO", "LLD", "RLD", "AP_SUPINE", "AP_ERECT");

	/***
	 * @return {body part, view} for the DICOM header: "Chest PA" -> {"Chest", "PA"}. A last word
	 *         that is not a known view stays part of the body part: "Chest" -> {"Chest", null}.
	 */
	static String[] splitBodyPartAndView(String bodyPart) {
		if (bodyPart == null || bodyPart.isBlank()) {
			return new String[] { null, null };
		}
		String value = bodyPart.trim().replaceAll("\\s+", " ");
		int space = value.lastIndexOf(' ');
		if (space > 0) {
			String last = value.substring(space + 1);
			if (VIEW_POSITIONS.contains(last.toUpperCase(Locale.ROOT))) {
				return new String[] { value.substring(0, space).trim(), last.toUpperCase(Locale.ROOT) };
			}
		}
		return new String[] { value, null };
	}

	private static String trimToNull(String value, int maxLength) {
		if (value == null || value.isBlank()) {
			return null;
		}
		return truncate(value.trim(), maxLength);
	}

	private static String truncate(String value, int maxLength) {
		return value.length() <= maxLength ? value : value.substring(0, maxLength);
	}

	static byte[] gzip(byte[] data) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(512, data.length / 2));
		try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
			gz.write(data);
		}
		return out.toByteArray();
	}

	private byte[] gunzip(byte[] compressed) throws IOException {
		// Same cap as upload (checkStoredSize), which includes JPEG/PNG -> DICOM expansion; anything bigger
		// is not ours.
		long limit = maxStoredContentBytes();
		try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
			byte[] decompressed = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, limit + 1));
			if (decompressed.length > limit) {
				throw new IOException("Decompressed document is too large");
			}
			return decompressed;
		}
	}

	private static String sha256Hex(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
