package com.iemr.mmu.service.clinicaldocument;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.multipart.MultipartFile;

import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentRepository.NewDocument;
import com.iemr.mmu.utils.CryptoUtil;

class ClinicalDocumentServiceTest {

	private static final long BEN_REG_ID = 501L;
	private static final String BEN_ID = "298765432109";
	private static final long BEN_ID_NUM = 298765432109L;

	@TempDir
	Path storageRoot;

	@Mock
	private ClinicalDocumentRepository repository;

	private final CryptoUtil cryptoUtil = new CryptoUtil();

	@InjectMocks
	private ClinicalDocumentService service;

	private long nextId = 100;

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);
		ReflectionTestUtils.setField(cryptoUtil, "configuredKey", Base64.getEncoder().encodeToString(new byte[32]));
		ReflectionTestUtils.invokeMethod(cryptoUtil, "init");
		ReflectionTestUtils.setField(service, "cryptoUtil", cryptoUtil);
		ReflectionTestUtils.setField(service, "storageRoot", storageRoot.toString());
		ReflectionTestUtils.setField(service, "maxFileSizeBytes", 5L * 1024 * 1024);
		ReflectionTestUtils.setField(service, "maxFilesPerUpload", 5);
		ReflectionTestUtils.setField(service, "maxFilesPerBulkUpload", 10);

		Map<String, Object> ben = new HashMap<>();
		ben.put("BeneficiaryRegID", BEN_REG_ID);
		ben.put("BeneficiaryID", BEN_ID);
		ben.put("FirstName", "Ravi");
		ben.put("LastName", "Sharma");
		ben.put("DOB", Timestamp.valueOf("1990-05-17 00:00:00"));
		ben.put("Gender", "Male");
		when(repository.findBeneficiary(BEN_ID_NUM)).thenReturn(ben);
		Map<String, Object> order = new HashMap<>();
		order.put("id", 1971L);
		order.put("external_order_id", BEN_ID + "-679366-XRAY_CHEST");
		order.put("status", "IN_PROGRESS");
		when(repository.findLatestOrder(BEN_ID_NUM, "XRAY_CHEST")).thenReturn(order);
		when(repository.insertDocument(any())).thenAnswer(inv -> nextId++);
	}

	private ClinicalDocumentService.UploadRequest request() {
		ClinicalDocumentService.UploadRequest r = new ClinicalDocumentService.UploadRequest();
		r.beneficiaryID = BEN_ID_NUM;
		r.documentType = "xray";
		r.bodyPart = "Chest PA";
		r.clinicalNotes = "Cough for 3 weeks";
		r.vanID = 12;
		r.parkingPlaceID = 3;
		r.createdBy = "labtech1";
		return r;
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> files(Map<String, Object> response) {
		return (List<Map<String, Object>>) response.get("files");
	}

	// ------------------------------------------------------------------ upload

	@Test
	void uploadsMultipleFilesConvertingImagesAndKeepingDicomAndPdf() throws IOException {
		byte[] jpeg = DicomUtilTest.image("jpg", BufferedImage.TYPE_INT_RGB);
		byte[] png = DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY);
		byte[] pdf = "%PDF-1.4\nreport".getBytes(StandardCharsets.US_ASCII);
		List<MultipartFile> upload = List.of(
				new MockMultipartFile("files", "chest-pa.jpg", "image/jpeg", jpeg),
				new MockMultipartFile("files", "chest-lat.png", "image/png", png),
				new MockMultipartFile("files", "report.pdf", "application/pdf", pdf));

		Map<String, Object> response = service.uploadDocuments(request(), upload);

		assertEquals(3, response.get("succeeded"));
		assertEquals(0, response.get("failed"));
		assertEquals("XRAY", response.get("documentType"));
		assertEquals(BEN_ID_NUM, response.get("beneficiaryID"));
		assertEquals(BEN_REG_ID, response.get("beneficiaryRegID"));
		assertEquals("XRAY_CHEST", response.get("orderType"));
		assertEquals(BEN_ID + "-679366-XRAY_CHEST", response.get("externalOrderId"));

		ArgumentCaptor<NewDocument> rows = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository, times(3)).insertDocument(rows.capture());
		List<NewDocument> saved = rows.getAllValues();

		for (NewDocument row : saved) {
			assertEquals(Long.valueOf(BEN_ID), row.beneficiaryID, "stores the Beneficiary ID, not BenRegId");
			assertEquals(BEN_ID + "-679366-XRAY_CHEST", row.externalOrderId, "every file linked to the latest order");
			assertEquals("XRAY", row.documentType);
			assertEquals(12, row.vanID);
			assertEquals(3, row.parkingPlaceID);
			assertEquals("labtech1", row.createdBy);
			assertEquals("Chest PA", row.bodyPart, "stored exactly as sent");
			assertEquals("Cough for 3 weeks", row.clinicalNotes);
			assertTrue(row.storedFileName.endsWith(".gz.enc"), "push service expects gzip+encrypted files");
			assertTrue(row.storedPath.startsWith("clinical/12/"));
			assertTrue(Files.isRegularFile(storageRoot.resolve(row.storedPath)));
		}
		assertEquals("application/dicom", saved.get(0).contentType);
		assertEquals("application/dicom", saved.get(1).contentType);
		assertEquals("application/pdf", saved.get(2).contentType);
		assertEquals("chest-pa.jpg", saved.get(0).originalFileName);

		// Both converted images are one study: same Study UID, instance numbers 1 and 2.
		Map<String, Object> first = DicomUtilTest.parse(readStored(saved.get(0)));
		Map<String, Object> second = DicomUtilTest.parse(readStored(saved.get(1)));
		assertEquals(BEN_ID, first.get("00100020"));
		assertEquals("CHEST", first.get("00180015"), "body part split out of 'Chest PA' for the header");
		assertEquals("PA", first.get("00185101"), "view split out of 'Chest PA' for the header");
		assertEquals("XRAY Chest PA", first.get("00081030"));
		assertEquals("Sharma^Ravi", first.get("00100010"), "DICOM PN is Family^Given, trailing empty parts dropped");
		assertEquals("M", first.get("00100040"));
		assertEquals("19900517", first.get("00100030"));
		assertEquals(response.get("studyInstanceUID"), first.get("0020000D"));
		assertEquals(first.get("0020000D"), second.get("0020000D"));
		assertEquals("1", first.get("00200013"));
		assertEquals("2", second.get("00200013"));
		assertEquals("Cough for 3 weeks", first.get("00204000"));

		assertArrayEquals(pdf, readStored(saved.get(2)), "PDF stored byte-for-byte");
		assertEquals(Boolean.TRUE, files(response).get(0).get("convertedToDicom"));
		assertEquals(Boolean.FALSE, files(response).get(2).get("convertedToDicom"));
	}

	@Test
	void uploadWithoutAnEncryptionKeyIsSavedWithTheLegacyEncryption() throws IOException {
		ReflectionTestUtils.setField(cryptoUtil, "configuredKey", "");
		ReflectionTestUtils.invokeMethod(cryptoUtil, "init");
		byte[] pdf = "%PDF-1.4\nhello".getBytes(StandardCharsets.US_ASCII);
		service.uploadDocuments(request(), List.of(new MockMultipartFile("files", "a.pdf", "application/pdf", pdf)));
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		String encrypted = Files.readString(storageRoot.resolve(row.getValue().storedPath));
		org.junit.jupiter.api.Assertions.assertFalse(encrypted.startsWith("AMRITv3:"), "legacy format, not managed");
		assertArrayEquals(pdf, readStored(row.getValue()));
	}

	@Test
	void storedFileIsReadableTheWayThePushServiceReadsIt() throws IOException {
		byte[] pdf = "%PDF-1.4\nhello".getBytes(StandardCharsets.US_ASCII);
		service.uploadDocuments(request(), List.of(new MockMultipartFile("files", "a.pdf", "application/pdf", pdf)));
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());

		// Mirrors DiagnosticDocumentPushServiceImpl + DiagnosticDocumentIngestService.
		String encrypted = Files.readString(storageRoot.resolve(row.getValue().storedPath));
		String base64Plaintext = cryptoUtil.decrypt(encrypted);
		assertNotNull(base64Plaintext);
		byte[] gz = Base64.getDecoder().decode(base64Plaintext);
		try (GZIPInputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
			byte[] plain = in.readAllBytes();
			assertArrayEquals(pdf, plain);
			assertEquals(row.getValue().sha256Hash, java.util.HexFormat.of()
					.formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(plain)));
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static byte[] dicomFor(String patientId) throws IOException {
		DicomUtil.StudyInfo patient = new DicomUtil.StudyInfo(patientId, "X^Y", null, "", null, null, "", null,
				DicomUtil.newUid(), DicomUtil.newUid(), null);
		return DicomUtil.toSecondaryCapture(DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY), patient, 1);
	}

	@Test
	void dicomWithMatchingPatientIdIsKeptAsIs() throws IOException {
		byte[] dicom = dicomFor(BEN_ID);

		Map<String, Object> response = service.uploadDocuments(request(),
				List.of(new MockMultipartFile("files", "IM0001", "application/octet-stream", dicom)));

		assertEquals(1, response.get("succeeded"));
		assertFalse(files(response).get(0).containsKey("warnings"), "no warnings field any more");
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		assertArrayEquals(dicom, readStored(row.getValue()), "uploaded DICOM must not be modified");
	}

	@Test
	void dicomWithAnotherPatientIdIsSavedWhileTheCheckIsOff() throws IOException {
		Map<String, Object> response = service.uploadDocuments(request(),
				List.of(new MockMultipartFile("files", "other.dcm", "application/dicom", dicomFor("999999999999"))));

		assertEquals(1, response.get("succeeded"));
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		assertEquals(BEN_ID_NUM, row.getValue().beneficiaryID, "stored against the request's beneficiary");
	}

	@Test
	@Disabled("DICOM Patient ID check is commented out for now (2026-12-07); re-enable with the check")
	void dicomWithPatientIdMismatchIsRejectedAndNotSaved() throws IOException {
		byte[] dicom = dicomFor("999999999999");

		Map<String, Object> response = service.uploadDocuments(request(),
				List.of(new MockMultipartFile("files", "IM0001", "application/octet-stream", dicom)));

		assertEquals(0, response.get("succeeded"));
		assertEquals(1, response.get("failed"));
		Map<String, Object> result = files(response).get(0);
		assertEquals("FAILED", result.get("status"));
		String error = (String) result.get("error");
		assertTrue(error.contains("does not match") && error.contains("999999999999") && error.contains(BEN_ID),
				error);
		verify(repository, never()).insertDocument(any());
		try (Stream<Path> stored = Files.walk(storageRoot)) {
			assertEquals(0, stored.filter(Files::isRegularFile).count(), "nothing written to disk");
		}
	}

	@Test
	@Disabled("DICOM Patient ID check is commented out for now (2026-12-07); re-enable with the check")
	void mismatchedDicomDoesNotBlockTheOtherFiles() throws IOException {
		byte[] png = DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY);
		Map<String, Object> response = service.uploadDocuments(request(),
				List.of(new MockMultipartFile("files", "other.dcm", "application/dicom", dicomFor("999999999999")),
						new MockMultipartFile("files", "own.dcm", "application/dicom", dicomFor(BEN_ID)),
						new MockMultipartFile("files", "chest.png", "image/png", png)));

		assertEquals(2, response.get("succeeded"));
		assertEquals(1, response.get("failed"));
		assertEquals("FAILED", files(response).get(0).get("status"));
		verify(repository, times(2)).insertDocument(any());
	}

	@Test
	void badFilesFailIndividuallyWithoutBlockingGoodOnes() throws IOException {
		byte[] png = DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY);
		List<MultipartFile> upload = List.of(
				new MockMultipartFile("files", "notes.txt", "text/plain", "hello".getBytes(StandardCharsets.US_ASCII)),
				new MockMultipartFile("files", "fake.jpg", "image/jpeg", png),
				new MockMultipartFile("files", "empty.png", "image/png", new byte[0]),
				new MockMultipartFile("files", "big.png", "image/png", new byte[6 * 1024 * 1024]),
				new MockMultipartFile("files", "good.png", "image/png", png));

		Map<String, Object> response = service.uploadDocuments(request(), upload);

		assertEquals(1, response.get("succeeded"));
		assertEquals(4, response.get("failed"));
		List<Map<String, Object>> results = files(response);
		assertTrue(((String) results.get(0).get("error")).contains("Unsupported file extension"));
		assertTrue(((String) results.get(1).get("error")).contains("does not match"));
		assertEquals("File is empty", results.get(2).get("error"));
		assertTrue(((String) results.get(3).get("error")).contains("maximum size"));
		assertEquals("SUCCESS", results.get(4).get("status"));
		verify(repository, times(1)).insertDocument(any());
	}

	@Test
	void requestLevelValidation() {
		List<MultipartFile> one = List.of(new MockMultipartFile("files", "a.pdf", "application/pdf",
				"%PDF-1.4".getBytes(StandardCharsets.US_ASCII)));

		ClinicalDocumentService.UploadRequest noVan = request();
		noVan.vanID = null;
		assertThrows(IllegalArgumentException.class, () -> service.uploadDocuments(noVan, one));

		ClinicalDocumentService.UploadRequest noUser = request();
		noUser.createdBy = " ";
		assertThrows(IllegalArgumentException.class, () -> service.uploadDocuments(noUser, one));

		assertThrows(IllegalArgumentException.class, () -> service.uploadDocuments(request(), List.of()));

		List<MultipartFile> tooMany = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			tooMany.addAll(one);
		}
		assertThrows(IllegalArgumentException.class, () -> service.uploadDocuments(request(), tooMany));

		ClinicalDocumentService.UploadRequest unknown = request();
		unknown.beneficiaryID = 404L;
		when(repository.findBeneficiary(404L)).thenReturn(null); // Mockito's default for Map is an empty map
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.uploadDocuments(unknown, one));
		assertTrue(e.getMessage().contains("Beneficiary not found"));

		verify(repository, never()).insertDocument(any());
	}

	@Test
	void fileIsRemovedWhenDatabaseInsertFails() throws IOException {
		when(repository.insertDocument(any())).thenThrow(new RuntimeException("db down"));
		Map<String, Object> response = service.uploadDocuments(request(), List.of(new MockMultipartFile("files",
				"a.pdf", "application/pdf", "%PDF-1.4".getBytes(StandardCharsets.US_ASCII))));

		assertEquals(0, response.get("succeeded"));
		assertEquals("Could not save file", files(response).get(0).get("error"));
		try (Stream<Path> stored = Files.walk(storageRoot)) {
			assertEquals(0, stored.filter(Files::isRegularFile).count(), "no orphan file left behind");
		}
	}

	@Test
	void documentTypeIsNormalised() {
		assertEquals("CLINICAL_DOC", ClinicalDocumentService.normaliseDocumentType(null));
		assertEquals("CLINICAL_DOC", ClinicalDocumentService.normaliseDocumentType("  "));
		assertEquals("LAB_REPORT", ClinicalDocumentService.normaliseDocumentType("lab-report"));
		assertEquals(30, ClinicalDocumentService.normaliseDocumentType("x".repeat(50)).length());
	}

	// ------------------------------------------------------------------ list / view

	@Test
	void listMapsRowsAndSyncStatus() {
		Map<String, Object> pending = new HashMap<>();
		pending.put("id", 7L);
		pending.put("document_type", "XRAY");
		pending.put("docsProcessed", "N");
		Map<String, Object> pushed = new HashMap<>();
		pushed.put("id", 8L);
		pushed.put("docsProcessed", "P");
		Map<String, Object> failed = new HashMap<>();
		failed.put("id", 9L);
		failed.put("docsProcessed", "F");
		when(repository.findDocumentsByBeneficiary(Long.valueOf(BEN_ID))).thenReturn(List.of(pending, pushed, failed));

		List<Map<String, Object>> docs = service.listDocuments(BEN_ID_NUM);
		verify(repository).findDocumentsByBeneficiary(BEN_ID_NUM); // looked up by Beneficiary ID

		assertEquals(7L, docs.get(0).get("documentId"));
		assertEquals("SAVED_ON_DEVICE", docs.get(0).get("syncStatus"));
		assertEquals("UPLOADED_TO_CLOUD", docs.get(1).get("syncStatus"));
		assertEquals("SYNC_FAILED", docs.get(2).get("syncStatus"));
		assertTrue(!docs.get(0).containsKey("storedPath"), "internal paths are not exposed");
		assertThrows(IllegalArgumentException.class, () -> service.listDocuments(null));
	}

	@Test
	void contentRoundTripsAndConvertedImagesGetDcmName() throws IOException {
		byte[] jpeg = DicomUtilTest.image("jpg", BufferedImage.TYPE_INT_RGB);
		service.uploadDocuments(request(), List.of(new MockMultipartFile("files", "chest.jpg", "image/jpeg", jpeg)));
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		stubFindDocument(100L, row.getValue().storedPath, "application/dicom", "chest.jpg");

		ClinicalDocumentService.DocumentContent content = service.getDocumentContent(100L);

		assertEquals("application/dicom", content.contentType);
		assertEquals("chest.dcm", content.fileName);
		assertArrayEquals(readStored(row.getValue()), content.bytes);
		when(repository.findDocument(12345L)).thenReturn(null); // Mockito's default for Map is an empty map
		assertNull(service.getDocumentContent(12345L));
	}

	@Test
	void largeCompressibleImageThatPassesUploadCanAlsoBeDownloaded() throws IOException {
		// 3000x3000 RGB PNG: tiny on upload (well under the 5 MB limit), ~27 MB once stored as DICOM pixels
		BufferedImage image = new BufferedImage(3000, 3000, BufferedImage.TYPE_INT_RGB);
		image.setRGB(10, 10, 0xFF0000); // not grayscale, so it is stored as 3-byte RGB
		java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
		javax.imageio.ImageIO.write(image, "png", png);
		service.uploadDocuments(request(),
				List.of(new MockMultipartFile("files", "chest.png", "image/png", png.toByteArray())));
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		stubFindDocument(100L, row.getValue().storedPath, "application/dicom", "chest.png");

		ClinicalDocumentService.DocumentContent content = service.getDocumentContent(100L);

		assertTrue(content.bytes.length > 27_000_000, "converted DICOM keeps every pixel");
	}

	@Test
	void contentRejectsPathsOutsideStorageRootAndMissingFiles() {
		stubFindDocument(1L, "../../etc/passwd", "text/plain", "x");
		assertThrows(IOException.class, () -> service.getDocumentContent(1L));

		stubFindDocument(2L, "clinical/12/20260101/missing.gz.enc", "application/pdf", "x.pdf");
		IOException e = assertThrows(IOException.class, () -> service.getDocumentContent(2L));
		assertTrue(e.getMessage().contains("not available on this device"));
	}

	@Test
	void uploadWithoutMatchingOrderIsSavedUnlinked() throws IOException {
		when(repository.findLatestOrder(BEN_ID_NUM, "XRAY_CHEST")).thenReturn(null);
		byte[] jpeg = DicomUtilTest.image("jpg", BufferedImage.TYPE_INT_RGB);
		Map<String, Object> response = service.uploadDocuments(request(),
				List.of(new MockMultipartFile("files", "a.jpg", "image/jpeg", jpeg)));
		assertEquals(1, response.get("succeeded"));
		assertNull(response.get("externalOrderId"));
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		assertNull(row.getValue().externalOrderId);
	}

	@Test
	void bodyPartIsSplitIntoBodyAndViewForTheHeader() {
		assertArrayEquals(new String[] { "Chest", "PA" }, ClinicalDocumentService.splitBodyPartAndView("Chest PA"));
		assertArrayEquals(new String[] { "chest", "LAT" }, ClinicalDocumentService.splitBodyPartAndView(" chest  lat "));
		assertArrayEquals(new String[] { "Chest", null }, ClinicalDocumentService.splitBodyPartAndView("Chest"));
		assertArrayEquals(new String[] { "Left Knee", null }, ClinicalDocumentService.splitBodyPartAndView("Left Knee"));
		assertArrayEquals(new String[] { null, null }, ClinicalDocumentService.splitBodyPartAndView(" "));
	}

	@Test
	void documentTypeMapsToOrderType() {
		assertEquals("XRAY_CHEST", ClinicalDocumentService.orderTypeFor("XRAY"));
		assertEquals("XRAY_CHEST", ClinicalDocumentService.orderTypeFor("CAD"));
		assertEquals("MTB", ClinicalDocumentService.orderTypeFor("MTB_REPORT"));
		assertEquals("MDR_RIF", ClinicalDocumentService.orderTypeFor("MDR_RIF"));
		assertNull(ClinicalDocumentService.orderTypeFor("CLINICAL_DOC"));
		assertNull(ClinicalDocumentService.orderTypeFor(null));
	}

	@Test
	void dicomSexFromGenderText() {
		assertEquals("M", ClinicalDocumentService.dicomSex("Male"));
		assertEquals("F", ClinicalDocumentService.dicomSex(" female "));
		assertEquals("O", ClinicalDocumentService.dicomSex("Transgender"));
		assertEquals("", ClinicalDocumentService.dicomSex(null));
		assertEquals("", ClinicalDocumentService.dicomSex(" "));
	}

	@Test
	void beneficiaryQueryUsesDbIdentityTables() {
		org.springframework.jdbc.core.JdbcTemplate jdbc = org.mockito.Mockito
				.mock(org.springframework.jdbc.core.JdbcTemplate.class);
		ClinicalDocumentRepository repo = new ClinicalDocumentRepository();
		ReflectionTestUtils.setField(repo, "jdbcTemplate", jdbc);
		repo.findBeneficiary(BEN_ID_NUM);

		List<String> queries = new ArrayList<>();
		for (org.mockito.invocation.Invocation call : org.mockito.Mockito.mockingDetails(jdbc).getInvocations()) {
			queries.add((String) call.getArgument(0));
		}
		assertEquals(1, queries.size());
		for (String query : queries) {
			assertTrue(query.contains("db_identity.i_beneficiarymapping"), query);
			assertTrue(query.contains("WHERE rg.BeneficiaryID = ?"), "searches by Beneficiary ID: " + query);
			assertTrue(!query.contains("i_beneficiary "), "db_iemr.i_beneficiary does not exist: " + query);
		}
	}

	// ------------------------------------------------------------------ helpers

	private void stubFindDocument(Long id, String storedPath, String contentType, String originalName) {
		Map<String, Object> row = new HashMap<>();
		row.put("id", id);
		row.put("stored_path", storedPath);
		row.put("content_type", contentType);
		row.put("original_file_name", originalName);
		when(repository.findDocument(id)).thenReturn(row);
	}

	private byte[] readStored(NewDocument row) throws IOException {
		String decrypted = cryptoUtil.decrypt(Files.readString(storageRoot.resolve(row.storedPath)));
		try (GZIPInputStream in = new GZIPInputStream(
				new java.io.ByteArrayInputStream(Base64.getDecoder().decode(decrypted)))) {
			return in.readAllBytes();
		}
	}

	// ------------------------------------------------------------------ tokenId (tb_diagnostic_order.id)

	private static Map<String, Object> orderRow(long id, Object beneficiaryId, String orderType, String externalOrderId) {
		Map<String, Object> o = new HashMap<>();
		o.put("id", id);
		o.put("beneficiary_id", beneficiaryId);
		o.put("order_type", orderType);
		o.put("external_order_id", externalOrderId);
		o.put("status", "EXPIRED");
		return o;
	}

	private ClinicalDocumentService.UploadRequest tokenRequest(long tokenId) {
		ClinicalDocumentService.UploadRequest r = request();
		r.beneficiaryID = null;
		r.tokenId = tokenId;
		return r;
	}

	@Test
	void tokenIdGivesTheBeneficiaryAndLinksFilesToThatOrderNotTheLatest() throws IOException {
		when(repository.findOrderById(1926L))
				.thenReturn(orderRow(1926L, BEN_ID_NUM, "XRAY_CHEST", BEN_ID + "-454016-XRAY_CHEST"));
		byte[] png = DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY);

		Map<String, Object> response = service.uploadDocuments(tokenRequest(1926L),
				List.of(new MockMultipartFile("files", "chest.png", "image/png", png)));

		assertEquals(1, response.get("succeeded"));
		assertEquals(1926L, response.get("tokenId"));
		assertEquals(BEN_ID_NUM, response.get("beneficiaryID"));
		assertEquals(BEN_ID + "-454016-XRAY_CHEST", response.get("externalOrderId"));
		ArgumentCaptor<NewDocument> row = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository).insertDocument(row.capture());
		assertEquals(BEN_ID_NUM, row.getValue().beneficiaryID, "stored against the order's Beneficiary ID");
		assertEquals(BEN_ID + "-454016-XRAY_CHEST", row.getValue().externalOrderId, "linked to the token's order");
		verify(repository, never()).findLatestOrder(any(), any());
	}

	@Test
	void unknownTokenIdIsRejected() {
		when(repository.findOrderById(999L)).thenReturn(null);
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.uploadDocuments(tokenRequest(999L), List.of()));
		assertEquals("Invalid tokenId: 999", e.getMessage());
		verify(repository, never()).insertDocument(any());
	}

	@Test
	void tokenOfAnotherTestTypeIsRejectedForAnXrayUpload() {
		when(repository.findOrderById(1930L)).thenReturn(orderRow(1930L, BEN_ID_NUM, "MTB", BEN_ID + "-1-MTB"));
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.uploadDocuments(tokenRequest(1930L), List.of()));
		assertEquals("tokenId 1930 is a MTB order, not XRAY_CHEST", e.getMessage());
	}

	@Test
	void beneficiaryIdThatDoesNotMatchTheTokenIsRejected() {
		when(repository.findOrderById(1926L))
				.thenReturn(orderRow(1926L, 111111111111L, "XRAY_CHEST", "111111111111-1-XRAY_CHEST"));
		ClinicalDocumentService.UploadRequest r = tokenRequest(1926L);
		r.beneficiaryID = BEN_ID_NUM;
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.uploadDocuments(r, List.of()));
		assertEquals("tokenId 1926 belongs to beneficiaryID 111111111111, not " + BEN_ID_NUM, e.getMessage());
	}

	// ------------------------------------------------------------------ bulk upload

	private static ClinicalDocumentService.BulkItem item(Long tokenId, Long beneficiaryID, MultipartFile... files) {
		ClinicalDocumentService.BulkItem i = new ClinicalDocumentService.BulkItem();
		i.setTokenId(tokenId);
		i.setBeneficiaryID(beneficiaryID);
		i.setDocumentType("XRAY");
		i.setBodyPart("Chest PA");
		i.setFiles(files.length == 0 ? null : List.of(files));
		return i;
	}

	private static ClinicalDocumentService.BulkUploadRequest bulk(ClinicalDocumentService.BulkItem... items) {
		ClinicalDocumentService.BulkUploadRequest r = new ClinicalDocumentService.BulkUploadRequest();
		r.setUploads(List.of(items));
		r.setVanID(409);
		r.setCreatedBy("labtech1");
		return r;
	}

	private static MultipartFile png(String name) throws IOException {
		return new MockMultipartFile("files", name, "image/png", DicomUtilTest.image("png", BufferedImage.TYPE_BYTE_GRAY));
	}

	@Test
	@SuppressWarnings("unchecked")
	void bulkUploadSavesEachBeneficiaryWithItsOwnFiles() throws IOException {
		long otherBen = 111111111111L;
		Map<String, Object> other = new HashMap<>();
		other.put("BeneficiaryRegID", 777L);
		other.put("BeneficiaryID", String.valueOf(otherBen));
		other.put("FirstName", "Asha");
		other.put("Gender", "Female");
		when(repository.findBeneficiary(otherBen)).thenReturn(other);
		when(repository.findOrderById(1926L))
				.thenReturn(orderRow(1926L, BEN_ID_NUM, "XRAY_CHEST", BEN_ID + "-454016-XRAY_CHEST"));
		when(repository.findOrderById(1925L))
				.thenReturn(orderRow(1925L, otherBen, "XRAY_CHEST", otherBen + "-377132-XRAY_CHEST"));

		Map<String, Object> response = service.bulkUpload(
				bulk(item(1926L, null, png("a.png"), png("b.png")), item(1925L, null, png("c.png"))));

		assertEquals(2, response.get("totalItems"));
		assertEquals(3, response.get("totalFiles"));
		assertEquals(3, response.get("succeeded"));
		assertEquals(0, response.get("failed"));
		List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
		assertEquals(0, results.get(0).get("index"));
		assertEquals(BEN_ID_NUM, results.get(0).get("beneficiaryID"));
		assertEquals(2, results.get(0).get("succeeded"));
		assertEquals(1, results.get(1).get("index"));
		assertEquals(otherBen, results.get(1).get("beneficiaryID"));

		ArgumentCaptor<NewDocument> rows = ArgumentCaptor.forClass(NewDocument.class);
		verify(repository, times(3)).insertDocument(rows.capture());
		assertEquals(BEN_ID_NUM, rows.getAllValues().get(0).beneficiaryID);
		assertEquals(BEN_ID_NUM, rows.getAllValues().get(1).beneficiaryID);
		assertEquals(otherBen, rows.getAllValues().get(2).beneficiaryID);
		assertEquals(otherBen + "-377132-XRAY_CHEST", rows.getAllValues().get(2).externalOrderId);
	}

	@Test
	@SuppressWarnings("unchecked")
	void bulkUploadBadTokenFailsOnlyItsOwnFiles() throws IOException {
		when(repository.findOrderById(1926L))
				.thenReturn(orderRow(1926L, BEN_ID_NUM, "XRAY_CHEST", BEN_ID + "-454016-XRAY_CHEST"));
		when(repository.findOrderById(999L)).thenReturn(null);

		Map<String, Object> response = service.bulkUpload(
				bulk(item(999L, null, png("bad.png")), item(1926L, null, png("good.png"))));

		assertEquals(1, response.get("succeeded"));
		assertEquals(1, response.get("failed"));
		List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
		assertEquals("Invalid tokenId: 999", results.get(0).get("error"));
		assertEquals(1, results.get(1).get("succeeded"));
		verify(repository, times(1)).insertDocument(any());
	}

	@Test
	void bulkUploadItemWithoutFilesIsRejected() throws IOException {
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.bulkUpload(bulk(item(1926L, null, png("a.png")), item(1925L, null))));
		assertEquals("uploads[1] needs at least one file", e.getMessage());
		verify(repository, never()).insertDocument(any());
	}

	@Test
	void bulkUploadItemWithoutTokenOrBeneficiaryIsRejected() throws IOException {
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.bulkUpload(bulk(item(null, null, png("a.png")))));
		assertEquals("uploads[0] needs a tokenId or beneficiaryID", e.getMessage());
	}

	@Test
	void bulkUploadOverTheFileLimitIsRejected() throws IOException {
		ReflectionTestUtils.setField(service, "maxFilesPerBulkUpload", 2);
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.bulkUpload(bulk(item(1926L, null, png("a.png"), png("b.png")), item(1925L, null, png("c.png")))));
		assertEquals("At most 2 files can be uploaded in one bulk upload", e.getMessage());
	}

	@Test
	void neitherTokenIdNorBeneficiaryIdIsRejected() {
		ClinicalDocumentService.UploadRequest r = request();
		r.beneficiaryID = null;
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> service.uploadDocuments(r, List.of()));
		assertEquals("tokenId or beneficiaryID is required", e.getMessage());
	}
}
