package com.iemr.mmu.service.dataSyncActivity;

import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

/**
 * STOP-931: short, readable reason why an upload failed, saved in the SyncFailureReason column
 * (VARCHAR(255) on some tables). The full error is logged by the caller.
 */
final class SyncFailureReason {

    /** Longest reason saved; fits the smallest SyncFailureReason column (VARCHAR(255)). */
    static final int MAX_LENGTH = 250;

    private SyncFailureReason() {
    }

    /** Reason for an upload that did not get an answer from central (central down, restarting, network). */
    static String forConnectionError(ResourceAccessException e) {
        return "Central not reachable: " + firstLine(rootMessage(e)) + ". Will retry.";
    }

    /** Reason for an HTTP error from central (e.g. 502 while central restarts). */
    static String forHttpError(RestClientResponseException e) {
        String status = e.getStatusText() == null ? "" : " " + e.getStatusText().trim();
        return "Central returned HTTP " + e.getStatusCode().value() + status + ". Will retry.";
    }

    /** Reason for any other error. */
    static String forOtherError(Exception e) {
        String message = firstLine(e.getMessage());
        return "Unexpected error: " + e.getClass().getSimpleName() + (message.isEmpty() ? "" : ": " + message);
    }

    /** Fits the reason in the column; null stays null. */
    static String fit(String reason) {
        if (reason == null || reason.length() <= MAX_LENGTH)
            return reason;
        return reason.substring(0, MAX_LENGTH - 3) + "...";
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root)
            root = root.getCause();
        String message = root.getMessage();
        return message == null || message.isBlank() ? root.getClass().getSimpleName() : message;
    }

    private static String firstLine(String text) {
        if (text == null)
            return "";
        String trimmed = text.trim();
        int end = trimmed.indexOf('\n');
        return end < 0 ? trimmed : trimmed.substring(0, end).trim();
    }
}
