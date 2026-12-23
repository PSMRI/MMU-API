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

import java.io.File;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.iemr.mmu.service.dataSyncLayerCentral.DiagnosticDocumentRepository;
import com.iemr.mmu.utils.CryptoUtil;

/**
 * Sends the van's diagnostic documents (X-ray images, reports) to the central server, which stores them and
 * answers with where each one is. It runs before the record upload: a stored document gets its location written
 * on its row, and that row then goes up with the records.
 *
 * Documents are read from disk and sent a batch at a time, a batch being limited by size and by count.
 *
 * - central stores a document: its row is marked sent with the location
 * - central refuses a document: marked 'F' with central's reason and sent again on the next run
 * - the file cannot be read or decrypted on this laptop: marked 'F' with a reason that starts with
 *   DiagnosticDocumentRepository.UNREADABLE_REASON; automatic runs then try it once a day, Sync now every time
 * - no usable answer (no connection, timeout, gateway error): nothing is marked and the run stops
 */
@Service
public class DocumentUploadStep implements SyncStep {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	public static final String SECTION_NAME = "Documents";

	private static final String GZIP_ENCRYPTED_FILE_SUFFIX = ".gz.enc";
	private static final Map<String, String> CONTENT_TYPE_EXTENSIONS = new HashMap<>();
	static {
		CONTENT_TYPE_EXTENSIONS.put("application/pdf", "pdf");
		CONTENT_TYPE_EXTENSIONS.put("image/jpeg", "jpg");
		CONTENT_TYPE_EXTENSIONS.put("image/png", "png");
		CONTENT_TYPE_EXTENSIONS.put("application/dicom", "dcm");
	}

	@Value("${diagnostic.documents.storage-root}")
	private String storageRoot;

	@Value("${diagnosticDocumentUploadUrl}")
	private String diagnosticDocumentUploadUrl;

	// most documents in one request
	@Value("${diagnosticDocument.push.batchSize:10}")
	private int batchSize;

	// a request is closed once its documents reach this size; the laptop and central proxies accept 50 MB
	@Value("${diagnosticDocument.push.maxBatchBytes:20000000}")
	private long maxBatchBytes;

	// a single file above this cannot go through the proxies (50 MB a request) and is reported, not sent
	@Value("${diagnosticDocument.push.maxDocumentBytes:40000000}")
	private long maxDocumentBytes;

	@Autowired
	private DiagnosticDocumentRepository diagnosticDocumentRepository;

	@Autowired
	private CryptoUtil cryptoUtil;

	@Autowired
	private CentralHttp centralHttp;

	@Override
	public String name() {
		return SyncRun.STEP_DOCUMENTS;
	}

	/** A run a user started tries every waiting document; an automatic run leaves out files it cannot read. */
	private static boolean includeUnreadable(SyncContext ctx) {
		return ctx.getRun().getTrigger() == SyncRun.Trigger.MANUAL;
	}

	@Override
	public void plan(SyncContext ctx) {
		try {
			int waiting = diagnosticDocumentRepository.countPendingDocuments(includeUnreadable(ctx));
			ctx.setPlan(name(), ctx.addItem(name(), null, SECTION_NAME, null, null, waiting));
		} catch (Exception e) {
			// not counted is not the same as nothing waiting: the section is shown as failed, and the documents
			// are tried on the next run
			logger.error("Documents could not be counted: {}", e.getMessage());
			SyncRun.Item item = ctx.addItem(name(), null, SECTION_NAME, null, null, 0);
			ctx.finished(item, SyncRun.ItemStatus.FAILED, "Documents could not be read: " + e.getMessage());
		}
	}

	@Override
	public void run(SyncContext ctx) throws SyncInterruptedException, SyncCancelledException {
		SyncRun.Item item = (SyncRun.Item) ctx.getPlan(name());
		if (item == null || item.getTotal() == 0 || item.getStatus() == SyncRun.ItemStatus.FAILED)
			return;
		ctx.started(item);
		List<Map<String, Object>> pending = diagnosticDocumentRepository
				.findPendingDocuments(includeUnreadable(ctx));
		if (!pending.isEmpty() && !new File(storageRoot).isDirectory())
			// the whole folder is missing (not mounted yet, wrong setting): that says nothing about a document
			throw new SyncInterruptedException(
					"The documents folder " + storageRoot + " is not available on this laptop");

		String stopReason = null;
		int next = 0;
		Map<String, Object> carried = null;
		while ((next < pending.size() || carried != null) && stopReason == null) {
			ctx.checkCancelled();
			List<Map<String, Object>> payload = new ArrayList<>();
			long bytes = 0;
			if (carried != null) {
				payload.add(carried);
				bytes = size(carried);
				carried = null;
			}
			while (next < pending.size() && payload.size() < Math.max(1, batchSize)) {
				Map<String, Object> document = read(ctx, item, pending.get(next++));
				if (document == null)
					continue;
				if (!payload.isEmpty() && bytes + size(document) > maxBatchBytes) {
					// it does not fit in this request: it opens the next one
					carried = document;
					break;
				}
				bytes += size(document);
				payload.add(document);
			}
			if (!payload.isEmpty())
				stopReason = sendBatch(ctx, item, payload);
		}
		if (stopReason != null)
			ctx.finished(item, item.getAccepted() > 0 ? SyncRun.ItemStatus.PARTIAL : SyncRun.ItemStatus.FAILED,
					stopReason);
		else
			ctx.finished(item);
		logger.info("Document upload: {} sent, {} not sent, {} counted", item.getAccepted(), item.getRejected(),
				item.getTotal());
	}

	private static long size(Map<String, Object> document) {
		return ((String) document.get("fileContentBase64")).length();
	}

	/** Reads and decrypts one document. Returns null, with the row marked, when its file cannot be used. */
	private Map<String, Object> read(SyncContext ctx, SyncRun.Item item, Map<String, Object> row) {
		Long id = asLong(row.get("id"));
		String storedPath = (String) row.get("stored_path");
		String content;
		try {
			Path filePath = Paths.get(storageRoot, storedPath);
			if (Files.size(filePath) > maxDocumentBytes)
				throw new IllegalStateException("the file is larger than " + (maxDocumentBytes / 1_000_000)
						+ " MB and cannot be sent in one request");
			content = cryptoUtil.decrypt(new String(Files.readAllBytes(filePath), StandardCharsets.UTF_8));
			if (content == null)
				throw new IllegalStateException("decrypt failed");
		} catch (Exception e) {
			String reason = DiagnosticDocumentRepository.UNREADABLE_REASON + e.getMessage();
			logger.warn("Document {} not sent: {}", id, reason);
			diagnosticDocumentRepository.markPushFailed(id, reason);
			ctx.progress(item, 0, 1, reason);
			return null;
		}
		String contentType = (String) row.get("content_type");
		Map<String, Object> document = new LinkedHashMap<>();
		document.put("documentId", id);
		document.put("diagnosticOrderId", asLong(row.get("diagnostic_order_id")));
		document.put("externalOrderId", row.get("external_order_id"));
		document.put("beneficiaryId", row.get("beneficiary_id"));
		document.put("orderType", row.get("order_type"));
		document.put("documentType", row.get("document_type"));
		document.put("storedFileName", row.get("stored_file_name"));
		document.put("sha256Hash", row.get("sha256_hash"));
		document.put("contentType", contentType);
		document.put("fileExtension", extensionFor(contentType));
		document.put("originalFileName", row.get("original_file_name"));
		document.put("vanID", row.get("vanID"));
		document.put("parkingPlaceID", row.get("parkingPlaceID"));
		document.put("vanSerialNo", row.get("vanSerialNo"));
		document.put("fileContentBase64", content);
		// "<name>.gz.enc" files were gzipped before encryption: the decrypted content is already base64(gzip),
		// so it is sent as it is and central decompresses it
		if (storedPath != null && storedPath.endsWith(GZIP_ENCRYPTED_FILE_SUFFIX))
			document.put("contentEncoding", "gzip");
		return document;
	}

	/**
	 * @return null to go on; a reason when central answered the whole batch with an error and the remaining
	 *         documents are left for the next run
	 */
	private String sendBatch(SyncContext ctx, SyncRun.Item item, List<Map<String, Object>> payload)
			throws SyncInterruptedException, SyncCancelledException {
		String body = centralHttp.post(diagnosticDocumentUploadUrl, new Gson().toJson(payload), ctx);

		List<Map<String, Object>> acks;
		String batchError = null;
		try {
			JsonElement parsed = JsonParser.parseString(body);
			if (!parsed.isJsonObject())
				throw new SyncInterruptedException("The central server sent an answer that could not be read");
			// central wraps every answer as {"data": [...], "statusCode": 200, ...}; the acks are under "data"
			JsonObject envelope = parsed.getAsJsonObject();
			boolean succeeded = envelope.has("statusCode") && envelope.get("statusCode").getAsInt() == 200;
			if (succeeded && (!envelope.has("data") || !envelope.get("data").isJsonArray()))
				// central says it worked but sent no list of results: that is not an answer about the documents
				throw new SyncInterruptedException("The central server sent an answer that could not be read");
			if (!succeeded) {
				batchError = envelope.has("errorMessage") && !envelope.get("errorMessage").isJsonNull()
						? envelope.get("errorMessage").getAsString()
						: "The central server reported a failure";
				acks = new ArrayList<>();
			} else {
				Type ackListType = new TypeToken<List<Map<String, Object>>>() {
				}.getType();
				acks = new Gson().fromJson(envelope.get("data"), ackListType);
			}
		} catch (com.google.gson.JsonParseException | IllegalStateException | UnsupportedOperationException e) {
			throw new SyncInterruptedException("The central server sent an answer that could not be read");
		}

		Map<Long, Map<String, Object>> waiting = new LinkedHashMap<>();
		for (Map<String, Object> document : payload)
			waiting.put((Long) document.get("documentId"), document);
		int accepted = 0;
		int rejected = 0;
		String firstReason = batchError;
		for (Map<String, Object> ack : acks) {
			Long id = ack.get("documentId") instanceof Number ? asLong(ack.get("documentId")) : null;
			if (id == null || waiting.remove(id) == null)
				continue;
			Object location = ack.get("s3Path");
			boolean stored = "SUCCESS".equalsIgnoreCase(String.valueOf(ack.get("status")));
			if (stored && location instanceof String && !((String) location).isBlank()) {
				diagnosticDocumentRepository.markPushedToCentral(id, (String) location);
				accepted++;
			} else {
				// stored without a location is no use: the document could never be found again
				String reason = stored ? "The central server did not say where it stored the document"
						: ack.get("error") != null ? String.valueOf(ack.get("error"))
								: "The central server did not accept the document";
				logger.warn("Central did not accept document {}: {}", id, reason);
				diagnosticDocumentRepository.markPushFailed(id, reason);
				rejected++;
				if (firstReason == null)
					firstReason = reason;
			}
		}
		// documents central said nothing about must not stay silently as they were
		String unanswered = batchError != null ? batchError : "No acknowledgement received from the central server";
		for (Long id : waiting.keySet()) {
			diagnosticDocumentRepository.markPushFailed(id, unanswered);
			rejected++;
			if (firstReason == null)
				firstReason = unanswered;
		}
		ctx.progress(item, accepted, rejected, firstReason);
		return batchError;
	}

	private static Long asLong(Object value) {
		return value == null ? null : ((Number) value).longValue();
	}

	static String extensionFor(String contentType) {
		if (contentType == null)
			return "bin";
		String extension = CONTENT_TYPE_EXTENSIONS.get(contentType.toLowerCase());
		if (extension != null)
			return extension;
		int slash = contentType.indexOf('/');
		return slash >= 0 && slash < contentType.length() - 1 ? contentType.substring(slash + 1) : "bin";
	}
}
