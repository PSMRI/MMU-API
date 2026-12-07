package com.iemr.mmu.service.clinicaldocument;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.service.clinicaldocument.ChunkedUploadService.FileDeclaration;
import com.iemr.mmu.service.clinicaldocument.ChunkedUploadService.StartRequest;
import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentRepository.NewDocument;
import com.iemr.mmu.utils.CryptoUtil;

class ChunkedUploadServiceTest {

	private static final String BEN_ID = "298765432109";
	private static final long BEN_ID_NUM = 298765432109L;
	private static final int CHUNK = (int) ChunkedUploadService.MIN_CHUNK_SIZE; // 64 KB
	private static final String USER = "7"; // the authenticated user who starts the sessions

	@TempDir
	Path storageRoot;

	@Mock
	private ClinicalDocumentRepository repository;

	private ChunkedUploadService chunked;
	private final AtomicInteger nextId = new AtomicInteger(500);

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);
		CryptoUtil crypto = new CryptoUtil();
		ReflectionTestUtils.setField(crypto, "configuredKey", java.util.Base64.getEncoder().encodeToString(new byte[32]));
		ReflectionTestUtils.invokeMethod(crypto, "init");
		ClinicalDocumentService documents = new ClinicalDocumentService();
		ReflectionTestUtils.setField(documents, "repository", repository);
		ReflectionTestUtils.setField(documents, "cryptoUtil", crypto);
		ReflectionTestUtils.setField(documents, "storageRoot", storageRoot.toString());
		ReflectionTestUtils.setField(documents, "maxFileSizeBytes", 5L * 1024 * 1024);
		ReflectionTestUtils.setField(documents, "maxFilesPerUpload", 5);

		chunked = new ChunkedUploadService();
		ReflectionTestUtils.setField(chunked, "documentService", documents);
		ReflectionTestUtils.setField(chunked, "cryptoUtil", crypto);
		ReflectionTestUtils.setField(chunked, "defaultChunkSize", (long) CHUNK);
		ReflectionTestUtils.setField(chunked, "sessionTtlHours", 24L);

		Map<String, Object> ben = new HashMap<>();
		ben.put("BeneficiaryRegID", 501L);
		ben.put("BeneficiaryID", BEN_ID);
		ben.put("FirstName", "Ravi");
		ben.put("LastName", "Sharma");
		ben.put("DOB", Timestamp.valueOf("1990-05-17 00:00:00"));
		ben.put("Gender", "Male");
		when(repository.findBeneficiary(BEN_ID_NUM)).thenReturn(ben);
		when(repository.findLatestOrder(BEN_ID_NUM, "XRAY_CHEST")).thenReturn(order("679366"));
		when(repository.insertDocument(any())).thenAnswer(inv -> (long) nextId.getAndIncrement());
	}

	private static Map<String, Object> order(String suffix) {
		Map<String, Object> order = new HashMap<>();
		order.put("external_order_id", BEN_ID + "-" + suffix + "-XRAY_CHEST");
		order.put("status", "IN_PROGRESS");
		return order;
	}

	private static StartRequest start(byte[]... files) throws Exception {
		StartRequest r = new StartRequest();
		r.beneficiaryID = BEN_ID_NUM;
		r.documentType = "XRAY";
		r.bodyPart = "Chest PA";
		r.clinicalNotes = "Cough for 3 weeks";
		r.vanID = 12;
		r.createdBy = "labtech1";
		r.files = new java.util.ArrayList<>();
		for (int i = 0; i < files.length; i++) {
			FileDeclaration f = new FileDeclaration();
			f.fileName = "image-" + i + (DicomUtil.detect(files[i]) == DicomUtil.FileType.PNG ? ".png" : ".pdf");
			f.sizeBytes = (long) files[i].length;
			f.sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(files[i]));
			r.files.add(f);
		}
		return r;
	}

	private static byte[] chunk(byte[] file, int index) {
		return Arrays.copyOfRange(file, index * CHUNK, Math.min(file.length, (index + 1) * CHUNK));
	}

	/** A PDF big enough to need several chunks. */
	private static byte[] pdf(int size) {
		byte[] data = new byte[size];
		byte[] header = "%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII);
		System.arraycopy(header, 0, data, 0, header.length);
		for (int i = header.length; i < size; i++) {
			data[i] = (byte) ('a' + i % 26);
		}
		return data;
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> files(Map<String, Object> response) {
		return (List<Map<String, Object>>) response.get("files");
	}

	@Test
	void resumesAfterAnInterruptionAndSavesTheFileOnce() throws Exception {
		byte[] file = pdf(CHUNK * 2 + 1000); // 3 chunks, the last one short
		Map<String, Object> started = chunked.start(start(file), USER);
		String sessionId = (String) started.get("sessionId");
		assertEquals(3, files(started).get(0).get("totalChunks"));
		assertEquals((long) CHUNK, started.get("chunkSizeBytes"));
		assertEquals(BEN_ID + "-679366-XRAY_CHEST", started.get("externalOrderId"));

		// chunks 0 and 2 arrive, then the connection drops
		chunked.uploadChunk(sessionId, USER, 0, 0, chunk(file, 0));
		Map<String, Object> progress = chunked.uploadChunk(sessionId, USER, 0, 2, chunk(file, 2));
		assertEquals("UPLOADING", progress.get("status"));
		assertEquals(List.of(1), progress.get("missingChunks"));

		// complete too early is refused and names the missing chunk
		IllegalArgumentException early = assertThrows(IllegalArgumentException.class,
				() -> chunked.complete(sessionId, USER, 0));
		assertTrue(early.getMessage().contains("[1]"));

		// the client asks what is missing, sends only that, then completes
		Map<String, Object> status = chunked.status(sessionId, USER);
		assertEquals(List.of(1), files(status).get(0).get("missingChunks"));
		chunked.uploadChunk(sessionId, USER, 0, 1, chunk(file, 1));
		assertEquals("UPLOADED", files(chunked.status(sessionId, USER)).get(0).get("status"));
		assertEquals(100, chunked.status(sessionId, USER).get("progressPercent"));

		Map<String, Object> result = chunked.complete(sessionId, USER, 0);
		assertEquals("SUCCESS", result.get("status"));
		assertEquals(500L, result.get("documentId"));

		// a retried complete (e.g. the response was lost) returns the same result, no second row
		Map<String, Object> again = chunked.complete(sessionId, USER, 0);
		assertEquals("SUCCESS", again.get("status"));
		assertEquals(500L, again.get("documentId"));
		verify(repository, times(1)).insertDocument(any());

		Map<String, Object> finalStatus = chunked.status(sessionId, USER);
		assertEquals(1, finalStatus.get("succeeded"));
		assertEquals(0, finalStatus.get("pending"));
		assertFalse(Files.exists(storageRoot.resolve("clinical-uploads").resolve(sessionId).resolve("file-0")),
				"chunks are deleted once the file is saved");
	}

	@Test
	void batchSharesOneStudyAndOneOrderEvenIfANewerOrderAppears() throws Exception {
		byte[] png = DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY);
		byte[] pdf = pdf(5000);
		Map<String, Object> started = chunked.start(start(png, pdf), USER);
		String sessionId = (String) started.get("sessionId");

		// a newer order is created while the upload is in progress
		when(repository.findLatestOrder(BEN_ID_NUM, "XRAY_CHEST")).thenReturn(order("999999"));

		for (int f = 0; f < 2; f++) {
			byte[] bytes = f == 0 ? png : pdf;
			int chunks = (bytes.length + CHUNK - 1) / CHUNK;
			for (int c = 0; c < chunks; c++) {
				chunked.uploadChunk(sessionId, USER, f, c, chunk(bytes, c));
			}
			assertEquals("SUCCESS", chunked.complete(sessionId, USER, f).get("status"));
		}

		ArgumentCaptor<NewDocument> rows = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository, times(2)).insertDocument(rows.capture());
		for (NewDocument row : rows.getAllValues()) {
			assertEquals(BEN_ID + "-679366-XRAY_CHEST", row.externalOrderId, "order found at start is kept");
			assertEquals("Chest PA", row.bodyPart);
			assertEquals(BEN_ID_NUM, row.beneficiaryID);
		}
		assertEquals("application/dicom", rows.getAllValues().get(0).contentType, "PNG converted to DICOM");
	}

	@Test
	void wrongChunkLengthIsRejected() throws Exception {
		byte[] file = pdf(CHUNK + 10);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> chunked.uploadChunk(sessionId, USER, 0, 0, new byte[100]));
		assertTrue(e.getMessage().contains("must be " + CHUNK + " bytes"));
		assertThrows(IllegalArgumentException.class, () -> chunked.uploadChunk(sessionId, USER, 0, 2, new byte[10]),
				"chunk index out of range");
		assertThrows(IllegalArgumentException.class, () -> chunked.uploadChunk(sessionId, USER, 1, 0, new byte[10]),
				"file index out of range");
	}

	@Test
	void checksumMismatchFailsTheFileWithoutSavingIt() throws Exception {
		byte[] file = pdf(3000);
		StartRequest request = start(file);
		request.files.get(0).sha256 = "0".repeat(64);
		String sessionId = (String) chunked.start(request, USER).get("sessionId");
		chunked.uploadChunk(sessionId, USER, 0, 0, file);

		Map<String, Object> result = chunked.complete(sessionId, USER, 0);
		assertEquals("FAILED", result.get("status"));
		assertTrue(((String) result.get("error")).contains("Checksum"));
		verify(repository, never()).insertDocument(any());
		assertEquals(1, chunked.status(sessionId, USER).get("failed"));
	}

	@Test
	@Disabled("DICOM Patient ID check is commented out for now (2026-12-07); re-enable with the check")
	void dicomWithAnotherPatientIdIsRejectedAndNotSaved() throws Exception {
		DicomUtil.StudyInfo other = new DicomUtil.StudyInfo("999999999999", "X^Y", null, "", null, null, "", null,
				DicomUtil.newUid(), DicomUtil.newUid(), null);
		byte[] dicom = DicomUtil.toSecondaryCapture(DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY), other, 1);
		StartRequest request = start(dicom);
		request.files.get(0).fileName = "other.dcm";
		String sessionId = (String) chunked.start(request, USER).get("sessionId");
		int chunks = (dicom.length + CHUNK - 1) / CHUNK;
		for (int c = 0; c < chunks; c++) {
			chunked.uploadChunk(sessionId, USER, 0, c, chunk(dicom, c));
		}

		Map<String, Object> result = chunked.complete(sessionId, USER, 0);
		assertEquals("FAILED", result.get("status"));
		assertTrue(((String) result.get("error")).contains("does not match"), (String) result.get("error"));
		assertFalse(result.containsKey("retryable"), "a mismatch is final, not a server error");
		verify(repository, never()).insertDocument(any());
		assertFalse(Files.exists(storageRoot.resolve("clinical")), "no document written to disk");
	}

	@Test
	void serverErrorKeepsTheChunksSoCompleteCanBeRetried() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		chunked.uploadChunk(sessionId, USER, 0, 0, file);

		when(repository.insertDocument(any())).thenThrow(new RuntimeException("db down"))
				.thenAnswer(inv -> 777L);
		Map<String, Object> first = chunked.complete(sessionId, USER, 0);
		assertEquals("FAILED", first.get("status"));
		assertEquals(true, first.get("retryable"));
		assertEquals("UPLOADED", files(chunked.status(sessionId, USER)).get(0).get("status"), "chunks kept");

		Map<String, Object> retry = chunked.complete(sessionId, USER, 0);
		assertEquals("SUCCESS", retry.get("status"));
		assertEquals(777L, retry.get("documentId"));
	}

	@Test
	void startValidatesTheRequest() throws Exception {
		StartRequest unknown = start(pdf(100));
		unknown.beneficiaryID = 111111111111L;
		when(repository.findBeneficiary(111111111111L)).thenReturn(null);
		assertThrows(IllegalArgumentException.class, () -> chunked.start(unknown, USER), "unknown beneficiary");

		StartRequest tooBig = start(pdf(100));
		tooBig.files.get(0).sizeBytes = 6L * 1024 * 1024;
		assertThrows(IllegalArgumentException.class, () -> chunked.start(tooBig, USER), "over the size limit");

		StartRequest none = start();
		assertThrows(IllegalArgumentException.class, () -> chunked.start(none, USER), "no files");

		assertFalse(Files.exists(storageRoot.resolve("clinical-uploads")) && Files.list(
				storageRoot.resolve("clinical-uploads")).findAny().isPresent(), "nothing left on disk");
	}

	@Test
	void invalidOrUnknownSessionIdsAreRejected() {
		assertThrows(IllegalArgumentException.class, () -> chunked.status("../../etc", USER));
		assertThrows(IllegalArgumentException.class,
				() -> chunked.status("6f1e1a52-0000-4000-8000-000000000000", USER));
	}

	@Test
	void cancelAndExpiryDeleteTheSession() throws Exception {
		byte[] file = pdf(3000);
		String cancelled = (String) chunked.start(start(file), USER).get("sessionId");
		chunked.uploadChunk(cancelled, USER, 0, 0, file);
		chunked.cancel(cancelled, USER);
		assertThrows(IllegalArgumentException.class, () -> chunked.status(cancelled, USER));

		String stale = (String) chunked.start(start(file), USER).get("sessionId");
		String fresh = (String) chunked.start(start(file), USER).get("sessionId");
		Path staleDir = storageRoot.resolve("clinical-uploads").resolve(stale);
		Files.setLastModifiedTime(staleDir, FileTime.from(Instant.now().minusSeconds(25 * 3600)));
		chunked.deleteExpiredSessions();
		assertFalse(Files.exists(staleDir));
		assertNotNull(chunked.status(fresh, USER));
	}

	@Test
	void retriedCompleteReturnsTheRowAnEarlierAttemptInsertedWithoutSavingAgain() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		chunked.uploadChunk(sessionId, USER, 0, 0, file);

		// an earlier complete inserted the row, then failed writing session.json, so the session still
		// shows the file as not completed
		String storedFileName = ChunkedUploadService.storedFileId(sessionId, 0) + ClinicalDocumentService.STORED_FILE_SUFFIX;
		Map<String, Object> row = new HashMap<>();
		row.put("id", 777L);
		row.put("original_file_name", "image-0.pdf");
		row.put("content_type", "application/pdf");
		row.put("document_type", "XRAY");
		row.put("order_type", "XRAY_CHEST");
		row.put("asset_type", "REPORT");
		row.put("external_order_id", BEN_ID + "-679366-XRAY_CHEST");
		row.put("sha256_hash", "abc");
		when(repository.findDocumentByStoredFileName(BEN_ID_NUM, storedFileName)).thenReturn(row);

		Map<String, Object> result = chunked.complete(sessionId, USER, 0);
		assertEquals("SUCCESS", result.get("status"));
		assertEquals(777L, result.get("documentId"));
		verify(repository, never()).insertDocument(any());
		assertEquals(1, chunked.status(sessionId, USER).get("succeeded"));
	}

	@Test
	void completeStoresTheFileUnderItsSessionDerivedName() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		chunked.uploadChunk(sessionId, USER, 0, 0, file);
		chunked.complete(sessionId, USER, 0);
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		assertEquals(ChunkedUploadService.storedFileId(sessionId, 0) + ClinicalDocumentService.STORED_FILE_SUFFIX,
				ReflectionTestUtils.getField(row.getValue(), "storedFileName"));
	}

	@Test
	void chunkAfterCancelIsRejectedAndLeavesNothingBehind() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		chunked.cancel(sessionId, USER);
		assertThrows(IllegalArgumentException.class, () -> chunked.uploadChunk(sessionId, USER, 0, 0, file));
		assertFalse(Files.exists(storageRoot.resolve("clinical-uploads").resolve(sessionId)));
	}
	@Test
	void onlyTheUserWhoStartedASessionCanUseIt() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		String other = "8";
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> chunked.status(sessionId, other));
		assertEquals("Upload session not found or expired", e.getMessage(), "same answer as an unknown session");
		assertThrows(IllegalArgumentException.class, () -> chunked.uploadChunk(sessionId, other, 0, 0, file));
		assertThrows(IllegalArgumentException.class, () -> chunked.complete(sessionId, other, 0));
		assertThrows(IllegalArgumentException.class, () -> chunked.cancel(sessionId, other));
		assertThrows(IllegalArgumentException.class, () -> chunked.status(sessionId, null));
		assertThrows(IllegalArgumentException.class, () -> chunked.start(start(file), null));
		// nothing was written or removed by the other user
		assertEquals("PENDING", files(chunked.status(sessionId, USER)).get(0).get("status"));
		chunked.uploadChunk(sessionId, USER, 0, 0, file);
		assertEquals("SUCCESS", chunked.complete(sessionId, USER, 0).get("status"));
	}

	@Test
	void cleanupKeepsASessionThatWasUsedWhileItWaitedForTheLock() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		Path dir = storageRoot.resolve("clinical-uploads").resolve(sessionId);
		Files.setLastModifiedTime(dir, FileTime.from(Instant.now().minusSeconds(25 * 3600)));
		@SuppressWarnings("unchecked")
		Map<String, Object> locks = (Map<String, Object>) ReflectionTestUtils.getField(chunked, "locks");
		Object lock = locks.computeIfAbsent(sessionId, k -> new Object());
		Thread cleanup;
		synchronized (lock) {
			cleanup = new Thread(chunked::deleteExpiredSessions);
			cleanup.start();
			// wait until cleanup has seen the old time and is blocked on the session lock
			for (int i = 0; i < 200 && cleanup.getState() != Thread.State.BLOCKED; i++) {
				Thread.sleep(10);
			}
			assertEquals(Thread.State.BLOCKED, cleanup.getState());
			Files.setLastModifiedTime(dir, FileTime.from(Instant.now())); // a chunk arrived meanwhile
		}
		cleanup.join(5000);
		assertTrue(Files.exists(dir), "refreshed session kept");
		assertNotNull(chunked.status(sessionId, USER));
	}

	@Test
	void negotiatedChunksFitTheMultipartLimits() throws Exception {
		ReflectionTestUtils.setField(chunked, "multipartMaxFileSize", "2MB");
		ReflectionTestUtils.setField(chunked, "multipartMaxRequestSize", "1050MB");
		assertEquals(2L * 1024 * 1024, chunked.maxChunkSize());
		ReflectionTestUtils.setField(chunked, "multipartMaxFileSize", "50MB");
		assertEquals(ChunkedUploadService.MAX_CHUNK_SIZE, chunked.maxChunkSize());
		ReflectionTestUtils.setField(chunked, "multipartMaxRequestSize", "10MB"); // Spring's default
		assertEquals(10L * 1024 * 1024 - ChunkedUploadService.MULTIPART_OVERHEAD_BYTES, chunked.maxChunkSize());

		ReflectionTestUtils.setField(chunked, "multipartMaxFileSize", "1MB");
		StartRequest request = start(pdf(3000));
		request.chunkSizeBytes = 8L * 1024 * 1024;
		assertEquals(1024L * 1024, chunked.start(request, USER).get("chunkSizeBytes"));
	}

	@Test
	void aChunkWhoseKeyIsMissingIsKeptForWhenTheKeyIsBack() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		chunked.uploadChunk(sessionId, USER, 0, 0, file);
		Path chunk = storageRoot.resolve("clinical-uploads").resolve(sessionId).resolve("file-0").resolve("0.part");
		CryptoUtil crypto = (CryptoUtil) ReflectionTestUtils.getField(chunked, "cryptoUtil");

		// restarted with another key: the chunk's key is not configured
		ReflectionTestUtils.setField(crypto, "configuredKey",
				java.util.Base64.getEncoder().encodeToString(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 }));
		ReflectionTestUtils.invokeMethod(crypto, "init");
		Map<String, Object> failed = chunked.complete(sessionId, USER, 0);
		assertEquals(true, failed.get("retryable"));
		assertTrue(Files.exists(chunk), "chunk kept");

		// the old key is back (as a previous key): the same complete now succeeds
		ReflectionTestUtils.setField(crypto, "previousKeys", java.util.Base64.getEncoder().encodeToString(new byte[32]));
		ReflectionTestUtils.invokeMethod(crypto, "init");
		assertEquals("SUCCESS", chunked.complete(sessionId, USER, 0).get("status"));
	}

	@Test
	void aDamagedChunkIsDroppedSoTheClientResendsIt() throws Exception {
		byte[] file = pdf(3000);
		String sessionId = (String) chunked.start(start(file), USER).get("sessionId");
		chunked.uploadChunk(sessionId, USER, 0, 0, file);
		Path chunk = storageRoot.resolve("clinical-uploads").resolve(sessionId).resolve("file-0").resolve("0.part");
		String stored = Files.readString(chunk);
		Files.writeString(chunk, stored.substring(0, stored.length() - 8) + "AAAAAAAA"); // flip the tail
		Map<String, Object> failed = chunked.complete(sessionId, USER, 0);
		assertEquals(true, failed.get("retryable"));
		assertFalse(Files.exists(chunk), "damaged chunk removed");
	}
}
