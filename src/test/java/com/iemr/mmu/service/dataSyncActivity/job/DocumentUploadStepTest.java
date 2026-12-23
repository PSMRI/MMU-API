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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.service.dataSyncLayerCentral.DiagnosticDocumentRepository;
import com.iemr.mmu.utils.CryptoUtil;

class DocumentUploadStepTest {

	private static final String URL = "http://central/documents";

	@TempDir
	Path storage;

	private DocumentUploadStep step;
	private DiagnosticDocumentRepository repo;
	private CentralHttp http;
	private SyncContext ctx;

	@BeforeEach
	void setUp() throws Exception {
		repo = mock(DiagnosticDocumentRepository.class);
		http = mock(CentralHttp.class);
		CryptoUtil crypto = mock(CryptoUtil.class);
		// the "encrypted" test file holds its content in upper case
		when(crypto.decrypt(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).toLowerCase());

		step = new DocumentUploadStep();
		ReflectionTestUtils.setField(step, "storageRoot", storage.toString());
		ReflectionTestUtils.setField(step, "diagnosticDocumentUploadUrl", URL);
		ReflectionTestUtils.setField(step, "batchSize", 10);
		ReflectionTestUtils.setField(step, "maxBatchBytes", 20_000_000L);
		ReflectionTestUtils.setField(step, "maxDocumentBytes", 40_000_000L);
		ReflectionTestUtils.setField(step, "diagnosticDocumentRepository", repo);
		ReflectionTestUtils.setField(step, "cryptoUtil", crypto);
		ReflectionTestUtils.setField(step, "centralHttp", http);
		ctx = context(SyncRun.Trigger.MANUAL);
	}

	private SyncContext context(SyncRun.Trigger trigger) {
		SyncContext c = new SyncContext(new SyncRun(SyncRun.Scope.UPLOAD, trigger, "nurse", 1L),
				mock(SyncRunStore.class), 403, "nurse", null);
		c.setSessionKey("KEY");
		return c;
	}

	private Map<String, Object> document(long id, boolean fileOnDisk) throws Exception {
		Map<String, Object> row = new HashMap<>();
		row.put("id", id);
		row.put("stored_path", "doc" + id + ".enc");
		row.put("content_type", "application/pdf");
		row.put("external_order_id", "ORD-" + id);
		if (fileOnDisk)
			Files.writeString(storage.resolve("doc" + id + ".enc"), "CONTENT" + id);
		return row;
	}

	private void waiting(boolean includeUnreadable, List<Map<String, Object>> rows) {
		when(repo.countPendingDocuments(includeUnreadable)).thenReturn(rows.size());
		when(repo.findPendingDocuments(includeUnreadable)).thenReturn(rows);
	}

	private static String acks(String... idAndResult) {
		StringBuilder sb = new StringBuilder();
		for (String a : idAndResult) {
			String[] p = a.split(":", 2);
			sb.append(sb.length() == 0 ? "" : ",").append("{\"documentId\":").append(p[0]);
			if (p[1].equals("ok"))
				sb.append(",\"status\":\"SUCCESS\",\"s3Path\":\"s3/").append(p[0]).append("\"}");
			else
				sb.append(",\"status\":\"FAILED\",\"error\":\"").append(p[1]).append("\"}");
		}
		return "{\"statusCode\":200,\"errorMessage\":\"Success\",\"data\":[" + sb + "]}";
	}

	private SyncRun.Item item() {
		return ctx.getRun().getItems().get(0);
	}

	private void planAndRun() throws Exception {
		step.plan(ctx);
		step.run(ctx);
	}

	@Test
	void aStoredDocumentIsMarkedSentWithItsLocation() throws Exception {
		waiting(true, List.of(document(1, true), document(2, true)));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("1:ok", "2:ok"));

		planAndRun();

		verify(repo).markPushedToCentral(1L, "s3/1");
		verify(repo).markPushedToCentral(2L, "s3/2");
		ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
		verify(http).post(eq(URL), body.capture(), eq(ctx));
		assertTrue(body.getValue().contains("\"fileContentBase64\":\"content1\""));
		assertTrue(body.getValue().contains("\"fileExtension\":\"pdf\""));
		assertEquals(SyncRun.ItemStatus.DONE, item().getStatus());
		assertEquals(2, item().getAccepted());
		assertEquals(DocumentUploadStep.SECTION_NAME, item().getGroupName());
	}

	@Test
	void aDocumentCentralRefusesIsMarkedFailedWithCentralsReason() throws Exception {
		waiting(true, List.of(document(1, true), document(2, true)));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("1:ok", "2:hash mismatch"));

		planAndRun();

		verify(repo).markPushedToCentral(1L, "s3/1");
		verify(repo).markPushFailed(2L, "hash mismatch");
		assertEquals(SyncRun.ItemStatus.PARTIAL, item().getStatus());
		assertEquals("hash mismatch", item().getFirstReason());
	}

	@Test
	void aFileThatCannotBeReadIsMarkedAsNotReadableAndTheOthersAreSent() throws Exception {
		waiting(true, List.of(document(1, false), document(2, true)));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("2:ok"));

		planAndRun();

		verify(repo).markPushFailed(eq(1L), startsWith(DiagnosticDocumentRepository.UNREADABLE_REASON));
		verify(repo).markPushedToCentral(2L, "s3/2");
		assertEquals(1, item().getAccepted());
		assertEquals(1, item().getRejected());
	}

	@Test
	void anAutomaticRunLeavesOutDocumentsItCouldNotRead() throws Exception {
		ctx = context(SyncRun.Trigger.ONLINE);
		waiting(false, List.of(document(2, true)));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("2:ok"));

		planAndRun();

		verify(repo).findPendingDocuments(false);
		verify(repo, never()).findPendingDocuments(true);
	}

	@Test
	void aMissingDocumentsFolderInterruptsTheRunAndMarksNothing() throws Exception {
		ReflectionTestUtils.setField(step, "storageRoot", storage.resolve("not-mounted").toString());
		waiting(true, List.of(document(1, true)));

		step.plan(ctx);
		assertThrows(SyncInterruptedException.class, () -> step.run(ctx));

		verify(repo, never()).markPushFailed(anyLong(), anyString());
	}

	@Test
	void whenCentralCannotBeReachedNoDocumentIsMarked() throws Exception {
		waiting(true, List.of(document(1, true)));
		when(http.post(eq(URL), anyString(), eq(ctx)))
				.thenThrow(new SyncInterruptedException(CentralHttp.NO_CONNECTION));

		step.plan(ctx);
		assertThrows(SyncInterruptedException.class, () -> step.run(ctx));

		verify(repo, never()).markPushFailed(anyLong(), anyString());
		verify(repo, never()).markPushedToCentral(anyLong(), any());
	}

	@Test
	void aRequestIsClosedWhenItsDocumentsReachTheSizeLimit() throws Exception {
		ReflectionTestUtils.setField(step, "maxBatchBytes", 10L);
		waiting(true, List.of(document(1, true), document(2, true), document(3, true)));
		// each file is 8 characters: a second one would take a request over 10, so every file goes alone
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("1:ok"), acks("2:ok"), acks("3:ok"));

		planAndRun();

		verify(http, times(3)).post(eq(URL), anyString(), eq(ctx));
		assertEquals(3, item().getAccepted());
	}

	@Test
	void aRequestHoldsNoMoreDocumentsThanTheCountLimit() throws Exception {
		ReflectionTestUtils.setField(step, "batchSize", 1);
		waiting(true, List.of(document(1, true), document(2, true)));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("1:ok"), acks("2:ok"));

		planAndRun();

		verify(http, times(2)).post(eq(URL), anyString(), eq(ctx));
	}

	@Test
	void anErrorForTheWholeRequestMarksItsDocumentsAndLeavesTheRest() throws Exception {
		ReflectionTestUtils.setField(step, "batchSize", 1);
		waiting(true, List.of(document(1, true), document(2, true)));
		when(http.post(eq(URL), anyString(), eq(ctx)))
				.thenReturn("{\"statusCode\":5000,\"errorMessage\":\"S3 not configured\"}");

		planAndRun();

		verify(repo).markPushFailed(1L, "S3 not configured");
		verify(repo, never()).markPushFailed(eq(2L), anyString());
		verify(http, times(1)).post(eq(URL), anyString(), eq(ctx));
		assertEquals(SyncRun.ItemStatus.FAILED, item().getStatus());
	}

	@Test
	void aDocumentCentralSaysNothingAboutIsMarkedFailed() throws Exception {
		waiting(true, List.of(document(1, true), document(2, true)));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("1:ok"));

		planAndRun();

		verify(repo).markPushFailed(2L, "No acknowledgement received from the central server");
	}

	@Test
	void aDocumentThatWouldTakeARequestOverTheLimitOpensTheNextRequest() throws Exception {
		ReflectionTestUtils.setField(step, "maxBatchBytes", 20L);
		waiting(true, List.of(document(1, true), document(2, true), document(3, true)));
		// each file is 8 characters: two fit under 20, the third does not
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn(acks("1:ok", "2:ok"), acks("3:ok"));

		planAndRun();

		verify(http, times(2)).post(eq(URL), anyString(), eq(ctx));
		assertEquals(3, item().getAccepted());
	}

	@Test
	void aFileTooLargeForOneRequestIsReportedAndNotSent() throws Exception {
		ReflectionTestUtils.setField(step, "maxDocumentBytes", 4L);
		waiting(true, List.of(document(1, true)));

		planAndRun();

		verify(http, never()).post(anyString(), anyString(), any());
		verify(repo).markPushFailed(eq(1L), startsWith(DiagnosticDocumentRepository.UNREADABLE_REASON));
	}

	@Test
	void aSuccessAnswerWithoutAListOfResultsInterruptsTheRunAndMarksNothing() throws Exception {
		waiting(true, List.of(document(1, true)));
		when(http.post(eq(URL), anyString(), eq(ctx))).thenReturn("{\"statusCode\":200,\"data\":{}}");

		step.plan(ctx);
		assertThrows(SyncInterruptedException.class, () -> step.run(ctx));

		verify(repo, never()).markPushFailed(anyLong(), anyString());
	}

	@Test
	void aDocumentStoredWithoutALocationIsNotMarkedAsSent() throws Exception {
		waiting(true, List.of(document(1, true)));
		when(http.post(eq(URL), anyString(), eq(ctx)))
				.thenReturn("{\"statusCode\":200,\"data\":[{\"documentId\":1,\"status\":\"SUCCESS\"}]}");

		planAndRun();

		verify(repo, never()).markPushedToCentral(anyLong(), any());
		verify(repo).markPushFailed(1L, "The central server did not say where it stored the document");
	}

	@Test
	void documentsThatCannotBeCountedAreReportedAsFailedNotAsNothingToSend() throws Exception {
		when(repo.countPendingDocuments(true)).thenThrow(new RuntimeException("lock wait timeout"));

		planAndRun();

		assertEquals(SyncRun.ItemStatus.FAILED, item().getStatus());
		verify(repo, never()).findPendingDocuments(true);
	}

	@Test
	void withNothingWaitingNothingIsReadOrSent() throws Exception {
		waiting(true, new ArrayList<>());

		planAndRun();

		assertEquals(SyncRun.ItemStatus.SKIPPED, item().getStatus());
		verify(repo, never()).findPendingDocuments(true);
		verify(http, never()).post(anyString(), anyString(), any());
	}

	@Test
	void anUnknownContentTypeKeepsItsSubtypeAsExtension() {
		assertEquals("dcm", DocumentUploadStep.extensionFor("application/dicom"));
		assertEquals("tiff", DocumentUploadStep.extensionFor("image/tiff"));
		assertEquals("bin", DocumentUploadStep.extensionFor(null));
	}
}
