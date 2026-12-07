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
package com.iemr.mmu.controller.clinicaldocument;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.iemr.mmu.service.clinicaldocument.ChunkedUploadService;
import com.iemr.mmu.service.clinicaldocument.ChunkedUploadService.StartRequest;
import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentService;
import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentService.DocumentContent;
import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentService.BulkUploadRequest;
import com.iemr.mmu.service.clinicaldocument.ClinicalDocumentService.UploadRequest;
import com.iemr.mmu.utils.response.OutputResponse;

import io.swagger.v3.oas.annotations.Operation;

/***
 * @purpose Camp clinical-document upload: for a beneficiary picked from
 *          /stopTb/clinicalAssessment/getBeneficiaries, upload one or more documents (DICOM, or JPEG/PNG converted to DICOM, or PDF) for the chosen
 *          beneficiary onto this van's disk, list them, and view one.
 */
@RestController
@RequestMapping(value = "/clinicalDocument", headers = "Authorization")
@PreAuthorize("hasRole('NURSE') || hasRole('DOCTOR') || hasRole('LAB_TECHNICIAN') || hasRole('LABTECHNICIAN') "
		+ "|| hasRole('RADIOLOGIST') || hasRole('RADIOGRAPHER')")
public class ClinicalDocumentController {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());
	private static final Gson GSON = new Gson();

	@Autowired
	private ClinicalDocumentService clinicalDocumentService;

	@Autowired
	private ChunkedUploadService chunkedUploadService;

	/** Runs one chunked-upload call and wraps its result (or error) in the usual OutputResponse. */
	@FunctionalInterface
	private interface Call {
		Object run() throws Exception;
	}

	/**
	 * The authenticated user's id (RoleAuthenticationFilter sets it as the principal). A chunked-upload session
	 * belongs to the user who started it; null when there is none, which the service rejects.
	 */
	private static String currentUserId() {
		Authentication auth = SecurityContextHolder.getContext().getAuthentication();
		return auth == null ? null : auth.getName();
	}

	private String respond(String action, Call call) {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(GSON.toJson(call.run()));
		} catch (IllegalArgumentException e) {
			response.setError(5000, e.getMessage());
		} catch (JsonParseException e) {
			response.setError(5000, "Invalid JSON body");
		} catch (Exception e) {
			logger.error("Error in chunked clinical-document upload: " + action, e);
			response.setError(5000, "Error in chunked upload: " + action);
		}
		return response.toString();
	}

	// ------------------------------------------------------------------ chunked, resumable upload (FR-22)

	@Operation(summary = "Chunked upload, step 1: declare the beneficiary and the files (name, size, optional sha256). "
			+ "Returns a sessionId, the chunk size and how many chunks each file has. The session belongs to the "
			+ "user who started it: only that user can send chunks, read its status, complete or cancel it.")
	@PostMapping(value = "/upload/start", consumes = MediaType.APPLICATION_JSON_VALUE,
			produces = MediaType.APPLICATION_JSON_VALUE)
	public String startChunkedUpload(@RequestBody String body) {
		return respond("start", () -> chunkedUploadService.start(GSON.fromJson(body, StartRequest.class),
				currentUserId()));
	}

	@Operation(summary = "Chunked upload, step 2: send one chunk (multipart part 'chunk'). Sending a chunk again "
			+ "replaces it. Returns that file's progress.")
	@PostMapping(value = "/upload/{sessionId}/files/{fileIndex}/chunks/{chunkIndex}",
			consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	public String uploadChunk(@PathVariable String sessionId, @PathVariable int fileIndex,
			@PathVariable int chunkIndex, @RequestParam("chunk") MultipartFile chunk) {
		return respond("chunk",
				() -> chunkedUploadService.uploadChunk(sessionId, currentUserId(), fileIndex, chunkIndex,
						chunk.getBytes()));
	}

	@Operation(summary = "Chunked upload: progress of every file and the chunks still missing (to resume after "
			+ "a dropped connection).")
	@GetMapping(value = "/upload/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
	public String chunkedUploadStatus(@PathVariable String sessionId) {
		return respond("status", () -> chunkedUploadService.status(sessionId, currentUserId()));
	}

	@Operation(summary = "Chunked upload, step 3: join a file's chunks and save it (same checks and DICOM "
			+ "conversion as /upload). Safe to call again: returns the same result without a second document.")
	@PostMapping(value = "/upload/{sessionId}/files/{fileIndex}/complete", produces = MediaType.APPLICATION_JSON_VALUE)
	public String completeChunkedFile(@PathVariable String sessionId, @PathVariable int fileIndex) {
		return respond("complete", () -> chunkedUploadService.complete(sessionId, currentUserId(), fileIndex));
	}

	@Operation(summary = "Chunked upload: cancel the session and delete its unfinished chunks. "
			+ "Files already completed stay saved.")
	@DeleteMapping(value = "/upload/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
	public String cancelChunkedUpload(@PathVariable String sessionId) {
		return respond("cancel", () -> {
			chunkedUploadService.cancel(sessionId, currentUserId());
			return java.util.Map.of("sessionId", sessionId, "cancelled", true);
		});
	}

	// ------------------------------------------------------------------ one-shot upload, list, view

	@Operation(summary = "Upload one or more clinical documents for a beneficiary and save them on this van's disk. "
			+ "DICOM is kept as-is; JPEG/PNG are converted to DICOM Secondary Capture; PDF is kept as-is.")
	@PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
			produces = MediaType.APPLICATION_JSON_VALUE)
	public String uploadDocuments(@RequestParam("files") List<MultipartFile> files,
			@RequestParam(required = false) Long beneficiaryID, @RequestParam(required = false) Long tokenId,
			@RequestParam(required = false) String documentType,
			@RequestParam(required = false) String bodyPart, @RequestParam(required = false) String clinicalNotes, @RequestParam Integer vanID,
			@RequestParam(required = false) Integer parkingPlaceID, @RequestParam String createdBy) {
		OutputResponse response = new OutputResponse();
		try {
			UploadRequest request = new UploadRequest();
			request.beneficiaryID = beneficiaryID;
			request.tokenId = tokenId;
			request.documentType = documentType;
			request.bodyPart = bodyPart;
			request.clinicalNotes = clinicalNotes;
			request.vanID = vanID;
			request.parkingPlaceID = parkingPlaceID;
			request.createdBy = createdBy;
			response.setResponse(GSON.toJson(clinicalDocumentService.uploadDocuments(request, files)));
		} catch (IllegalArgumentException e) {
			response.setError(5000, e.getMessage());
		} catch (Exception e) {
			logger.error("Error uploading clinical documents for beneficiaryID=" + beneficiaryID + ", tokenId=" + tokenId, e);
			response.setError(5000, "Error uploading clinical documents");
		}
		return response.toString();
	}

	@Operation(summary = "Bulk upload: documents for several beneficiaries in one request, as multipart form-data "
			+ "with one indexed item per beneficiary: uploads[0].tokenId (or uploads[0].beneficiaryID), "
			+ "uploads[0].documentType, uploads[0].bodyPart, uploads[0].clinicalNotes and one or more "
			+ "uploads[0].files; then uploads[1]..., plus vanID, parkingPlaceID and createdBy for all of them. "
			+ "Each item is saved as one study with the same checks as /upload, and succeeds or fails on its own.")
	@PostMapping(value = "/bulkUpload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
			produces = MediaType.APPLICATION_JSON_VALUE)
	public String bulkUploadDocuments(@ModelAttribute BulkUploadRequest request) {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(GSON.toJson(clinicalDocumentService.bulkUpload(request)));
		} catch (IllegalArgumentException e) {
			response.setError(5000, e.getMessage());
		} catch (Exception e) {
			logger.error("Error in bulk upload of clinical documents", e);
			response.setError(5000, "Error uploading clinical documents");
		}
		return response.toString();
	}

	@Operation(summary = "List a beneficiary's documents (newest first)")
	@GetMapping(value = "/list", produces = MediaType.APPLICATION_JSON_VALUE)
	public String listDocuments(@RequestParam Long beneficiaryID) {
		OutputResponse response = new OutputResponse();
		try {
			response.setResponse(GSON.toJson(clinicalDocumentService.listDocuments(beneficiaryID)));
		} catch (IllegalArgumentException e) {
			response.setError(5000, e.getMessage());
		} catch (Exception e) {
			logger.error("Error listing clinical documents for beneficiaryID=" + beneficiaryID, e);
			response.setError(5000, "Error listing clinical documents");
		}
		return response.toString();
	}

	@Operation(summary = "View/download one document stored on this van's disk")
	@GetMapping(value = "/{documentId}/content")
	public ResponseEntity<byte[]> getDocumentContent(@PathVariable Long documentId,
			@RequestParam(required = false, defaultValue = "false") boolean download) {
		try {
			DocumentContent content = clinicalDocumentService.getDocumentContent(documentId);
			if (content == null) {
				return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
			}
			ContentDisposition disposition = (download ? ContentDisposition.attachment() : ContentDisposition.inline())
					.filename(content.fileName, java.nio.charset.StandardCharsets.UTF_8).build();
			return ResponseEntity.ok().contentType(MediaType.parseMediaType(content.contentType))
					.header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
					.header("X-Content-Type-Options", "nosniff").body(content.bytes);
		} catch (Exception e) {
			logger.error("Error reading clinical document id=" + documentId, e);
			return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).build();
		}
	}
}
