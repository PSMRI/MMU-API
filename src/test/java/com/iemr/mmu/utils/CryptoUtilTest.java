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

	private static final String KEY = java.util.Base64.getEncoder().encodeToString(new byte[32]);

	@Test
	void withADeploymentKeyNewFilesUseTheManagedFormat() {
		CryptoUtil managed = new CryptoUtil(KEY);
		String encrypted = managed.encrypt("hello");
		assertEquals(true, encrypted.startsWith(CryptoUtil.MANAGED_PREFIX));
		assertEquals("hello", managed.decrypt(encrypted));
		// the legacy util (no key) cannot read it, and a different key cannot either
		assertEquals(null, cryptoUtil.decrypt(encrypted));
		String otherKey = java.util.Base64.getEncoder().encodeToString(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10,
				11, 12, 13, 14, 15, 16 });
		assertEquals(null, new CryptoUtil(otherKey).decrypt(encrypted));
	}

	@Test
	void withADeploymentKeyExistingLegacyFilesAreStillReadable() {
		String legacy = cryptoUtil.encrypt("old file");
		assertEquals("old file", new CryptoUtil(KEY).decrypt(legacy));
	}

	@Test
	void withoutAKeyNewFilesStayInTheLegacyFormat() {
		String encrypted = new CryptoUtil(null).encrypt("x");
		assertEquals(false, encrypted.startsWith(CryptoUtil.MANAGED_PREFIX));
		assertEquals("x", cryptoUtil.decrypt(encrypted));
	}

	@Test
	void anInvalidKeyFailsAtStartup() {
		org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> new CryptoUtil("not base64!"));
		org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
				() -> new CryptoUtil(java.util.Base64.getEncoder().encodeToString(new byte[10])));
	}
}
