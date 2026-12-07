package com.iemr.mmu.service.dataSyncLayerCentral;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/** The document push is bounded as a whole, including a body write the server stops reading. */
class DiagnosticDocumentPushDeadlineTest {

	@Test
	void aServerThatStopsReadingTheUploadCannotBlockThePushPastItsDeadline() throws Exception {
		List<Socket> accepted = new ArrayList<>();
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			server.setReceiveBufferSize(4096);
			Thread acceptor = new Thread(() -> {
				try {
					accepted.add(server.accept()); // accept, then never read
				} catch (Exception ignored) {
					// closed by the test
				}
			});
			acceptor.setDaemon(true);
			acceptor.start();

			HttpHeaders headers = new HttpHeaders();
			headers.setContentType(MediaType.APPLICATION_JSON);
			// far more than the socket buffers hold, so the write blocks
			HttpEntity<Object> request = new HttpEntity<>("x".repeat(64 * 1024 * 1024), headers);
			String url = "http://127.0.0.1:" + server.getLocalPort() + "/dataSync/diagnostic-documents";

			long started = System.currentTimeMillis();
			// 1 s deadline on the whole request: the stalled body write must not outlast it
			RuntimeException e = assertThrows(RuntimeException.class,
					() -> DiagnosticDocumentPushServiceImpl.postWithDeadline(url, request, 5000, 1000));
			long took = System.currentTimeMillis() - started;
			assertTrue(took < 30_000, "push ended " + took + " ms after it started");
			assertTrue(e.getMessage().contains("timed out"), e.getMessage());
		} finally {
			for (Socket s : accepted) {
				s.close();
			}
		}
	}
}
