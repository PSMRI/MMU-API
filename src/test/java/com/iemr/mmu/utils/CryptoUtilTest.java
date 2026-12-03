package com.iemr.mmu.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

class CryptoUtilTest {

	private final CryptoUtil cryptoUtil = new CryptoUtil();

	@Test
	void encryptIsTheInverseOfDecryptForEveryPaddingLength() {
		// lengths 0..33 exercise every custom-padding length (1..16) at least twice
		StringBuilder value = new StringBuilder();
		for (int length = 0; length <= 33; length++) {
			String plain = value.toString();
			String encrypted = cryptoUtil.encrypt(plain);
			assertNotEquals(plain, encrypted);
			assertEquals(plain, cryptoUtil.decrypt(encrypted), "length " + length);
			value.append((char) ('A' + length % 26));
		}
	}

	@Test
	void roundTripsBase64Payload() {
		String base64 = java.util.Base64.getEncoder().encodeToString(new byte[] { 0, 1, 2, (byte) 255, 42 });
		assertEquals(base64, cryptoUtil.decrypt(cryptoUtil.encrypt(base64)));
	}
}
