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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.ToNumberPolicy;
import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentService.UploadContext;
import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentService.UploadRequest;
import com.iemr.mmu.utils.CryptoUtil;

/***
 * @purpose Chunked, resumable version of /clinicalDocument/upload (FR-22).
 *          <ol>
 *          <li>start: the client declares the batch (beneficiary + file names and sizes); gets a
 *          sessionId, the chunk size and the number of chunks per file.</li>
 *          <li>chunk: the client sends each chunk; sending one again simply replaces it.</li>
 *          <li>status: after a dropped connection or a page reload the client asks which chunks
 *          are missing and sends only those. Also gives per-file and overall progress.</li>
 *          <li>complete (per file): the server joins the chunks, checks size and checksum, and
 *          saves the file exactly like the one-shot upload. Calling it again returns the same
 *          result, so a retry never creates a second document.</li>
 *          </ol>
 *          Sessions live on disk under storage-root/clinical-uploads/&lt;sessionId&gt;/ (chunks
 *          encrypted like stored documents), so an upload resumes even after a server restart.
 *          Sessions with no activity for clinical.documents.chunk-session-ttl-hours are deleted.
 */
@Service
public class ChunkedUploadService {

	private static final Logger logger = LoggerFactory.getLogger(ChunkedUploadService.class);
	private static final Gson GSON = new GsonBuilder().serializeNulls()
			.setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create(); // documentId stays a whole number

	static final String SESSIONS_DIRECTORY = "clinical-uploads";
	private static final String SESSION_FILE = "session.json";
	private static final String CHUNK_SUFFIX = ".part";
	static final long MIN_CHUNK_SIZE = 64L * 1024;
	static final long MAX_CHUNK_SIZE = 10L * 1024 * 1024;

	static final String STATUS_PENDING = "PENDING";
	static final String STATUS_UPLOADING = "UPLOADING";
	static final String STATUS_UPLOADED = "UPLOADED"; // every chunk received, not completed yet
	static final String STATUS_SUCCESS = "SUCCESS";
	static final String STATUS_FAILED = "FAILED";

	@Value("${clinical.documents.chunk-size-bytes:1048576}")
	private long defaultChunkSize;

	@Value("${clinical.documents.chunk-session-ttl-hours:24}")
	private long sessionTtlHours;

	/** The largest part a multipart request may carry (Spring's default is 1MB): a chunk must fit in it. */
	@Value("${spring.servlet.multipart.max-file-size:1MB}")
	private String multipartMaxFileSize;

	/** The largest whole multipart request (Spring's default is 10MB): a chunk plus its part headers. */
	@Value("${spring.servlet.multipart.max-request-size:10MB}")
	private String multipartMaxRequestSize;

	/** Room left in a chunk request for the multipart boundary and part headers. */
	static final long MULTIPART_OVERHEAD_BYTES = 16L * 1024;

	@Autowired
	private ClinicalDocumentService documentService;

	@Autowired
	private CryptoUtil cryptoUtil;

	/** One lock per session: completes and session.json writes never race. */
	private final Map<String, Object> locks = new ConcurrentHashMap<>();

	// ------------------------------------------------------------------ request / state

	/** Body of POST /clinicalDocument/upload/start. */
	public static final class StartRequest {
		public Long beneficiaryID; // optional when tokenId is sent
		public Long tokenId; // tb_diagnostic_order.id shown in the app; gives the beneficiary and the order
		public String documentType;
		public String bodyPart;
		public String clinicalNotes;
		public Integer vanID;
		public Integer parkingPlaceID;
		public String createdBy;
		public Long chunkSizeBytes; // optional, server default otherwise
		public List<FileDeclaration> files;
	}

	public static final class FileDeclaration {
		public String fileName;
		public Long sizeBytes;
		public String sha256; // optional, hex SHA-256 of the whole file; checked on complete
	}

	/** What is kept in session.json. */
	static final class Session {
		String sessionId;
		String ownerUserId; // the authenticated user who started it; the only one who may use it
		long createdAtMillis;
		UploadRequest request;
		String studyInstanceUid;
		String seriesInstanceUid;
		String studyDateTime; // ISO LocalDateTime
		String externalOrderId; // fixed at start, so every file of the batch links to the same order
		long chunkSize;
		List<SessionFile> files;
	}

	static final class SessionFile {
		int fileIndex;
		String fileName;
		long sizeBytes;
		String sha256;
		int totalChunks;
		Map<String, Object> result; // set once completed (SUCCESS, or a final FAILED)
	}

	// ------------------------------------------------------------------ start

	/** ownerUserId: the authenticated caller; every later call on the session must come from the same user. */
	public Map<String, Object> start(StartRequest body, String ownerUserId) throws IOException {
		requireCaller(ownerUserId);
		cryptoUtil.checkCanEncrypt();
		if (body == null) {
			throw new IllegalArgumentException("Request body is required");
		}
		UploadRequest request = new UploadRequest();
		request.beneficiaryID = body.beneficiaryID;
		request.tokenId = body.tokenId;
		request.documentType = body.documentType;
		request.bodyPart = body.bodyPart;
		request.clinicalNotes = body.clinicalNotes;
		request.vanID = body.vanID;
		request.parkingPlaceID = body.parkingPlaceID;
		request.createdBy = body.createdBy;
		documentService.validateRequest(request);
		if (body.files == null || body.files.isEmpty()) {
			throw new IllegalArgumentException("At least one file is required");
		}
		documentService.validateFileCount(body.files.size());

		long chunkSize = body.chunkSizeBytes != null ? body.chunkSizeBytes : defaultChunkSize;
		chunkSize = Math.max(MIN_CHUNK_SIZE, Math.min(maxChunkSize(), chunkSize));

		Session session = new Session();
		session.sessionId = UUID.randomUUID().toString();
		session.ownerUserId = ownerUserId;
		session.createdAtMillis = System.currentTimeMillis();
		session.request = request;
		session.studyInstanceUid = DicomUtil.newUid();
		session.seriesInstanceUid = DicomUtil.newUid();
		session.studyDateTime = LocalDateTime.now().withNano(0).toString();
		session.chunkSize = chunkSize;
		session.files = new ArrayList<>();
		for (int i = 0; i < body.files.size(); i++) {
			FileDeclaration declared = body.files.get(i);
			if (declared == null || declared.sizeBytes == null || declared.sizeBytes <= 0) {
				throw new IllegalArgumentException("files[" + i + "].sizeBytes must be greater than 0");
			}
			documentService.checkSize(declared.sizeBytes);
			String sha = declared.sha256 != null ? declared.sha256.trim().toLowerCase(Locale.ROOT) : null;
			if (sha != null && !sha.isEmpty() && !sha.matches("[0-9a-f]{64}")) {
				throw new IllegalArgumentException("files[" + i + "].sha256 must be 64 hex characters");
			}
			SessionFile file = new SessionFile();
			file.fileIndex = i;
			file.fileName = ClinicalDocumentService.cleanFileName(declared.fileName);
			file.sizeBytes = declared.sizeBytes;
			file.sha256 = sha == null || sha.isEmpty() ? null : sha;
			file.totalChunks = (int) ((declared.sizeBytes + chunkSize - 1) / chunkSize);
			session.files.add(file);
		}

		// Fails fast on an unknown beneficiary, and fixes the order link for the whole batch.
		UploadContext ctx = documentService.prepare(request, session.studyInstanceUid, session.seriesInstanceUid,
				LocalDateTime.parse(session.studyDateTime));
		session.externalOrderId = ctx.externalOrderId;

		Files.createDirectories(sessionDir(session.sessionId));
		writeSession(session);
		// The session id is a bearer of the upload: kept out of info logs.
		logger.info("Started chunked clinical-document upload for beneficiaryID={} ({} files)",
				request.beneficiaryID, session.files.size());
		logger.debug("Chunked upload session id: {}", session.sessionId);

		Map<String, Object> response = ctx.summary();
		response.put("sessionId", session.sessionId);
		response.put("chunkSizeBytes", chunkSize);
		response.putAll(progress(session));
		return response;
	}

	// ------------------------------------------------------------------ chunk

	public Map<String, Object> uploadChunk(String sessionId, String callerUserId, int fileIndex, int chunkIndex,
			byte[] data) throws IOException {
		// Same lock as complete/cancel/expiry, held from reading the session to writing the chunk: a cancel
		// can no longer delete the session between those steps and leave an orphan chunk behind.
		synchronized (lock(sessionId)) {
			return uploadChunkLocked(sessionId, callerUserId, fileIndex, chunkIndex, data);
		}
	}

	private Map<String, Object> uploadChunkLocked(String sessionId, String callerUserId, int fileIndex,
			int chunkIndex, byte[] data) throws IOException {
		Session session = readOwnSession(sessionId, callerUserId);
		SessionFile file = file(session, fileIndex);
		if (file.result != null) {
			throw new IllegalArgumentException("File " + fileIndex + " is already completed");
		}
		if (chunkIndex < 0 || chunkIndex >= file.totalChunks) {
			throw new IllegalArgumentException(
					"chunkIndex must be between 0 and " + (file.totalChunks - 1) + " for file " + fileIndex);
		}
		long expected = expectedChunkLength(session, file, chunkIndex);
		if (data == null || data.length != expected) {
			throw new IllegalArgumentException("Chunk " + chunkIndex + " of file " + fileIndex + " must be " + expected
					+ " bytes, received " + (data == null ? 0 : data.length));
		}
		String encrypted = cryptoUtil.encrypt(Base64.getEncoder().encodeToString(data));
		if (encrypted == null) {
			throw new IOException("Encryption failed");
		}
		Path target = chunkPath(sessionId, fileIndex, chunkIndex);
		Files.createDirectories(target.getParent());
		Path temp = Files.createTempFile(target.getParent(), "chunk-", ".tmp");
		try {
			Files.write(temp, encrypted.getBytes(StandardCharsets.UTF_8));
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(temp);
		}
		touch(sessionId);

		Map<String, Object> response = new LinkedHashMap<>();
		response.put("sessionId", sessionId);
		response.put("chunkIndex", chunkIndex);
		response.putAll(fileProgress(session, file));
		return response;
	}

	// ------------------------------------------------------------------ status

	public Map<String, Object> status(String sessionId, String callerUserId) throws IOException {
		// Under the session lock, like complete and cancel: the manifest and the chunk directory are read
		// together, so a file completed in between is never reported as pending with every chunk missing.
		synchronized (lock(sessionId)) {
			Session session = readOwnSession(sessionId, callerUserId);
			Map<String, Object> response = new LinkedHashMap<>();
			response.put("sessionId", sessionId);
			response.put("beneficiaryID", session.request.beneficiaryID);
			response.put("documentType", ClinicalDocumentService.normaliseDocumentType(session.request.documentType));
			response.put("externalOrderId", session.externalOrderId);
			response.put("studyInstanceUID", session.studyInstanceUid);
			response.put("chunkSizeBytes", session.chunkSize);
			response.putAll(progress(session));
			return response;
		}
	}

	// ------------------------------------------------------------------ complete

	/***
	 * @return the file's result: SUCCESS (with documentId) or FAILED (with error).
	 *         A file rejected for its content (wrong type, size or checksum) is FAILED for good;
	 *         a server-side error (disk, database) leaves the chunks in place so complete can
	 *         simply be called again.
	 */
	public Map<String, Object> complete(String sessionId, String callerUserId, int fileIndex) throws IOException {
		synchronized (lock(sessionId)) {
			Session session = readOwnSession(sessionId, callerUserId);
			SessionFile file = file(session, fileIndex);
			if (file.result != null) {
				return withIndex(file, file.result); // already done: same answer, no second row
			}
			List<Integer> missing = missingChunks(session, file);
			if (!missing.isEmpty()) {
				throw new IllegalArgumentException("File " + fileIndex + " is missing " + missing.size()
						+ " chunk(s): " + preview(missing));
			}

			// A previous complete may have saved the file and inserted its row, then failed writing session.json.
			// The stored file name is derived from (session, file), so that row is found and returned instead of
			// saving the file a second time.
			String storedFileId = storedFileId(sessionId, fileIndex);
			Map<String, Object> saved = documentService.findSavedDocument(session.request.beneficiaryID, storedFileId);
			if (saved != null) {
				file.result = saved;
				writeSession(session);
				deleteRecursively(fileDir(sessionId, fileIndex));
				return withIndex(file, saved);
			}

			Map<String, Object> result;
			boolean finalResult = true;
			try {
				byte[] content = assemble(session, file);
				if (content.length != file.sizeBytes) {
					throw new IllegalArgumentException(
							"File size is " + content.length + " bytes, expected " + file.sizeBytes);
				}
				if (file.sha256 != null && !file.sha256.equals(sha256Hex(content))) {
					throw new IllegalArgumentException("Checksum does not match; the file was corrupted in transit");
				}
				UploadContext ctx = context(session);
				result = documentService.saveOne(file.fileName, content, ctx, fileIndex + 1, storedFileId);
			} catch (IllegalArgumentException e) {
				result = ClinicalDocumentService.failure(file.fileName,
						documentService.describeFailure(e, file.fileName, session.request.beneficiaryID));
			} catch (IOException | RuntimeException e) {
				result = ClinicalDocumentService.failure(file.fileName,
						documentService.describeFailure(e, file.fileName, session.request.beneficiaryID));
				result.put("retryable", true);
				finalResult = false;
			}

			if (finalResult) {
				file.result = result;
				writeSession(session);
				deleteRecursively(fileDir(sessionId, fileIndex)); // chunks no longer needed
			}
			return withIndex(file, result);
		}
	}

	// ------------------------------------------------------------------ cancel / cleanup

	public void cancel(String sessionId, String callerUserId) throws IOException {
		synchronized (lock(sessionId)) {
			readOwnSession(sessionId, callerUserId); // 404-style error if unknown or not the caller's
			deleteRecursively(sessionDir(sessionId));
		}
		locks.remove(sessionId);
	}

	/** Deletes sessions with no activity (start, chunk or complete) for the configured TTL. */
	@Scheduled(initialDelayString = "${clinical.documents.chunk-session-cleanup-initial-ms:600000}",
			fixedDelayString = "${clinical.documents.chunk-session-cleanup-ms:3600000}")
	public void deleteExpiredSessions() {
		Path root;
		try {
			root = sessionsRoot();
		} catch (IOException e) {
			return;
		}
		if (!Files.isDirectory(root)) {
			return;
		}
		Instant cutoff = Instant.now().minusSeconds(sessionTtlHours * 3600);
		try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root)) {
			for (Path dir : dirs) {
				try {
					if (Files.isDirectory(dir) && Files.getLastModifiedTime(dir).toInstant().isBefore(cutoff)) {
						boolean deleted = false;
						synchronized (lock(dir.getFileName().toString())) {
							// Checked again under the lock: a chunk written while this waited refreshed the
							// session's last activity, and that session must not be deleted.
							if (Files.isDirectory(dir) && Files.getLastModifiedTime(dir).toInstant().isBefore(cutoff)) {
								deleteRecursively(dir);
								deleted = true;
							}
						}
						if (deleted) {
							locks.remove(dir.getFileName().toString());
							logger.info("Deleted an expired chunked upload session");
							logger.debug("Expired chunked upload session id: {}", dir.getFileName());
						}
					}
				} catch (IOException e) {
					logger.warn("Could not delete an expired upload session: {}", e.getMessage());
				}
			}
		} catch (IOException e) {
			logger.warn("Could not scan chunked upload sessions: {}", e.getMessage());
		}
	}

	// ------------------------------------------------------------------ progress

	private Map<String, Object> progress(Session session) throws IOException {
		long totalBytes = 0;
		long bytesReceived = 0;
		int succeeded = 0;
		int failed = 0;
		List<Map<String, Object>> files = new ArrayList<>();
		for (SessionFile file : session.files) {
			Map<String, Object> fp = fileProgress(session, file);
			totalBytes += file.sizeBytes;
			bytesReceived += (Long) fp.get("bytesReceived");
			if (STATUS_SUCCESS.equals(fp.get("status"))) {
				succeeded++;
			} else if (STATUS_FAILED.equals(fp.get("status"))) {
				failed++;
			}
			files.add(fp);
		}
		Map<String, Object> progress = new LinkedHashMap<>();
		progress.put("totalFiles", session.files.size());
		progress.put("succeeded", succeeded);
		progress.put("failed", failed);
		progress.put("pending", session.files.size() - succeeded - failed);
		progress.put("totalBytes", totalBytes);
		progress.put("bytesReceived", bytesReceived);
		progress.put("progressPercent", percent(bytesReceived, totalBytes));
		progress.put("files", files);
		return progress;
	}

	private Map<String, Object> fileProgress(Session session, SessionFile file) throws IOException {
		Map<String, Object> fp = new LinkedHashMap<>();
		fp.put("fileIndex", file.fileIndex);
		fp.put("fileName", file.fileName);
		fp.put("sizeBytes", file.sizeBytes);
		fp.put("totalChunks", file.totalChunks);
		if (file.result != null) {
			fp.put("status", file.result.get("status"));
			fp.put("receivedChunks", file.totalChunks);
			fp.put("missingChunks", List.of());
			fp.put("bytesReceived", file.sizeBytes);
			fp.put("progressPercent", 100);
			fp.put("result", file.result);
			return fp;
		}
		List<Integer> missing = missingChunks(session, file);
		long received = 0;
		for (int i = 0; i < file.totalChunks; i++) {
			if (!missing.contains(i)) {
				received += expectedChunkLength(session, file, i);
			}
		}
		fp.put("status", missing.isEmpty() ? STATUS_UPLOADED
				: missing.size() == file.totalChunks ? STATUS_PENDING : STATUS_UPLOADING);
		fp.put("receivedChunks", file.totalChunks - missing.size());
		fp.put("missingChunks", missing);
		fp.put("bytesReceived", received);
		fp.put("progressPercent", percent(received, file.sizeBytes));
		return fp;
	}

	private static int percent(long part, long whole) {
		return whole <= 0 ? 0 : (int) Math.min(100, (part * 100) / whole);
	}

	// ------------------------------------------------------------------ helpers

	private UploadContext context(Session session) {
		UploadContext ctx = documentService.prepare(session.request, session.studyInstanceUid,
				session.seriesInstanceUid, LocalDateTime.parse(session.studyDateTime));
		ctx.externalOrderId = session.externalOrderId; // the order found at start links the whole batch
		return ctx;
	}

	private List<Integer> missingChunks(Session session, SessionFile file) throws IOException {
		List<Integer> missing = new ArrayList<>();
		for (int i = 0; i < file.totalChunks; i++) {
			if (!Files.isRegularFile(chunkPath(session.sessionId, file.fileIndex, i))) {
				missing.add(i);
			}
		}
		return missing;
	}

	private byte[] assemble(Session session, SessionFile file) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream((int) file.sizeBytes);
		for (int i = 0; i < file.totalChunks; i++) {
			Path chunk = chunkPath(session.sessionId, file.fileIndex, i);
			String decrypted;
			try {
				decrypted = cryptoUtil.decryptOrExplain(new String(Files.readAllBytes(chunk), StandardCharsets.UTF_8));
			} catch (CryptoUtil.KeyUnavailableException e) {
				// The chunk may be intact: its key is just not configured here (e.g. after a restart with another
				// key). Kept, so restoring the key lets the next complete succeed. Retryable.
				throw new IOException("Chunk " + i + " cannot be decrypted with the configured keys: " + e.getMessage());
			} catch (CryptoUtil.CorruptedDataException e) {
				Files.deleteIfExists(chunk); // damaged: make the client resend it
				throw new IllegalStateException("Chunk " + i + " could not be read; please resend it");
			}
			out.write(Base64.getDecoder().decode(decrypted));
		}
		return out.toByteArray();
	}

	private static long expectedChunkLength(Session session, SessionFile file, int chunkIndex) {
		long start = chunkIndex * session.chunkSize;
		return Math.min(session.chunkSize, file.sizeBytes - start);
	}

	private static SessionFile file(Session session, int fileIndex) {
		if (fileIndex < 0 || fileIndex >= session.files.size()) {
			throw new IllegalArgumentException(
					"fileIndex must be between 0 and " + (session.files.size() - 1));
		}
		return session.files.get(fileIndex);
	}

	private static Map<String, Object> withIndex(SessionFile file, Map<String, Object> result) {
		Map<String, Object> response = new LinkedHashMap<>();
		response.put("fileIndex", file.fileIndex);
		response.putAll(result);
		return response;
	}

	private static String preview(List<Integer> indexes) {
		return indexes.size() <= 20 ? indexes.toString() : indexes.subList(0, 20) + " ...";
	}

	/** Stable per (session, file), so a retried complete can find the row an earlier attempt inserted. */
	static String storedFileId(String sessionId, int fileIndex) {
		return UUID.nameUUIDFromBytes(("clinical-upload/" + sessionId + "/" + fileIndex).getBytes(StandardCharsets.UTF_8))
				.toString();
	}

	/**
	 * The chunk size cap: MAX_CHUNK_SIZE, or less when the multipart limits would not let a chunk of that size
	 * through to uploadChunk (the part limit, and the request limit less the multipart overhead).
	 */
	long maxChunkSize() {
		long cap = MAX_CHUNK_SIZE;
		long part = limitBytes(multipartMaxFileSize, DataSize.ofMegabytes(1).toBytes());
		if (part >= 0) {
			cap = Math.min(cap, part);
		}
		long request = limitBytes(multipartMaxRequestSize, DataSize.ofMegabytes(10).toBytes());
		if (request >= 0) {
			cap = Math.min(cap, request - MULTIPART_OVERHEAD_BYTES);
		}
		return Math.max(MIN_CHUNK_SIZE, cap);
	}

	/** A Spring multipart limit in bytes (negative = unlimited); fallback when unreadable. */
	private static long limitBytes(String value, long fallback) {
		try {
			return value == null || value.isBlank() ? fallback : DataSize.parse(value.trim()).toBytes();
		} catch (RuntimeException e) {
			return fallback;
		}
	}

	private static void requireCaller(String userId) {
		if (userId == null || userId.isBlank()) {
			throw new IllegalArgumentException("An authenticated user is required");
		}
	}

	/**
	 * The session, only for the user who started it. Another user (or a session with no recorded owner) gets
	 * the same answer as an unknown session, so nothing about it is revealed or changed.
	 */
	private Session readOwnSession(String sessionId, String callerUserId) throws IOException {
		requireCaller(callerUserId);
		Session session = readSession(sessionId);
		if (session.ownerUserId == null || !session.ownerUserId.equals(callerUserId)) {
			throw new IllegalArgumentException("Upload session not found or expired");
		}
		return session;
	}

	private Object lock(String sessionId) {
		return locks.computeIfAbsent(sessionId, k -> new Object());
	}

	private Session readSession(String sessionId) throws IOException {
		Path file = sessionDir(sessionId).resolve(SESSION_FILE);
		if (!Files.isRegularFile(file)) {
			throw new IllegalArgumentException("Upload session not found or expired");
		}
		return GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Session.class);
	}

	private void writeSession(Session session) throws IOException {
		Path dir = sessionDir(session.sessionId);
		Path temp = Files.createTempFile(dir, "session-", ".tmp");
		try {
			Files.writeString(temp, GSON.toJson(session), StandardCharsets.UTF_8);
			Files.move(temp, dir.resolve(SESSION_FILE), StandardCopyOption.REPLACE_EXISTING,
					StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(temp);
		}
		touch(session.sessionId);
	}

	/** The session directory's modified time is its last activity, used for expiry. */
	private void touch(String sessionId) throws IOException {
		Files.setLastModifiedTime(sessionDir(sessionId), FileTime.from(Instant.now()));
	}

	private Path sessionsRoot() throws IOException {
		return documentService.resolveInsideStorageRoot(SESSIONS_DIRECTORY);
	}

	/** Only a real UUID is accepted, so a session id can never point outside the sessions folder. */
	private Path sessionDir(String sessionId) throws IOException {
		String id;
		try {
			id = UUID.fromString(sessionId).toString();
		} catch (IllegalArgumentException | NullPointerException e) {
			throw new IllegalArgumentException("Invalid sessionId");
		}
		if (!id.equalsIgnoreCase(sessionId)) {
			throw new IllegalArgumentException("Invalid sessionId");
		}
		return sessionsRoot().resolve(id);
	}

	private Path fileDir(String sessionId, int fileIndex) throws IOException {
		return sessionDir(sessionId).resolve("file-" + fileIndex);
	}

	private Path chunkPath(String sessionId, int fileIndex, int chunkIndex) throws IOException {
		return fileDir(sessionId, fileIndex).resolve(chunkIndex + CHUNK_SUFFIX);
	}

	private static void deleteRecursively(Path path) throws IOException {
		if (!Files.exists(path)) {
			return;
		}
		try (Stream<Path> walk = Files.walk(path)) {
			for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
				Files.deleteIfExists(p);
			}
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
