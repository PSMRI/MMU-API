package com.iemr.mmu.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

class CryptoUtilTest {

	private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
	private static final String OTHER_KEY = Base64.getEncoder()
			.encodeToString(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 });

	/** No deployment key: new files use the legacy encryption, which FLW-API can read. */
	private final CryptoUtil legacy = new CryptoUtil(null);

	@Test
	void legacyEncryptIsTheInverseOfDecryptForEveryPaddingLength() {
		// lengths 0..33 exercise every custom-padding length (1..16) at least twice
		StringBuilder value = new StringBuilder();
		for (int length = 0; length <= 33; length++) {
			String plain = value.toString();
			String encrypted = legacy.encrypt(plain);
			assertNotEquals(plain, encrypted);
			assertEquals(plain, legacy.decrypt(encrypted), "length " + length);
			value.append((char) ('A' + length % 26));
		}
	}

	@Test
	void roundTripsBase64Payload() {
		String base64 = Base64.getEncoder().encodeToString(new byte[] { 0, 1, 2, (byte) 255, 42 });
		assertEquals(base64, legacy.decrypt(legacy.encrypt(base64)));
		CryptoUtil managed = new CryptoUtil(KEY);
		assertEquals(base64, managed.decrypt(managed.encrypt(base64)));
	}

	@Test
	void withoutAKeyNewFilesUseTheLegacyEncryption() {
		CryptoUtil none = new CryptoUtil(null);
		String encrypted = none.encrypt("x");
		assertNotNull(encrypted);
		assertFalse(encrypted.startsWith(CryptoUtil.MANAGED_PREFIX));
		assertEquals("x", none.decrypt(encrypted));
		// existing legacy files are still read
		assertEquals("old file", none.decrypt(legacy.encrypt("old file")));
	}

	@Test
	void withADeploymentKeyNewFilesUseTheManagedFormatWithTheKeyId() {
		CryptoUtil managed = new CryptoUtil(KEY);
		String encrypted = managed.encrypt("hello");
		assertTrue(encrypted.startsWith(CryptoUtil.MANAGED_PREFIX));
		assertTrue(encrypted.substring(CryptoUtil.MANAGED_PREFIX.length()).matches("[0-9a-f]{16}:.+"), encrypted);
		assertEquals("hello", managed.decrypt(encrypted));
		// without that key it cannot be read
		assertNull(new CryptoUtil(null).decrypt(encrypted));
		assertNull(new CryptoUtil(OTHER_KEY).decrypt(encrypted));
	}

	@Test
	void withADeploymentKeyExistingLegacyFilesAreStillReadable() {
		assertEquals("old file", new CryptoUtil(KEY).decrypt(legacy.encrypt("old file")));
	}

	@Test
	void afterAKeyChangeFilesWrittenUnderThePreviousKeyStayReadable() {
		String underOld = new CryptoUtil(KEY).encrypt("written before the change");
		CryptoUtil rotated = new CryptoUtil(OTHER_KEY, KEY);
		assertEquals("written before the change", rotated.decrypt(underOld));
		String underNew = rotated.encrypt("written after");
		assertNotEquals(underOld.substring(0, 25), underNew.substring(0, 25), "new key id");
		assertEquals("written after", rotated.decrypt(underNew));
	}

	@Test
	void managedFilesWithoutAKeyIdAreReadWithAnyConfiguredKey() throws Exception {
		String v1 = CryptoUtil.MANAGED_V1_PREFIX + gcm(new byte[32], "first managed format");
		assertEquals("first managed format", new CryptoUtil(KEY).decrypt(v1));
		assertEquals("first managed format", new CryptoUtil(OTHER_KEY, KEY).decrypt(v1));
		// no matching key: reported as a missing key, since it cannot be told from damage
		assertThrows(CryptoUtil.KeyUnavailableException.class, () -> new CryptoUtil(OTHER_KEY).decryptOrExplain(v1));
	}

	@Test
	void aMissingKeyIsToldApartFromDamagedData() {
		String encrypted = new CryptoUtil(KEY).encrypt("hello");
		assertThrows(CryptoUtil.KeyUnavailableException.class, () -> new CryptoUtil(OTHER_KEY).decryptOrExplain(encrypted));
		assertThrows(CryptoUtil.KeyUnavailableException.class, () -> new CryptoUtil(null).decryptOrExplain(encrypted));
		String damaged = encrypted.substring(0, encrypted.length() - 8) + "AAAAAAAA";
		assertThrows(CryptoUtil.CorruptedDataException.class, () -> new CryptoUtil(KEY).decryptOrExplain(damaged));
		assertThrows(CryptoUtil.CorruptedDataException.class, () -> new CryptoUtil(KEY).decryptOrExplain("not a file"));
	}

	@Test
	void anInvalidKeyFailsAtStartup() {
		assertThrows(IllegalStateException.class, () -> new CryptoUtil("not base64!"));
		assertThrows(IllegalStateException.class, () -> new CryptoUtil(Base64.getEncoder().encodeToString(new byte[10])));
		assertThrows(IllegalStateException.class, () -> new CryptoUtil(KEY, "not base64!"));
	}

	/** The managed format as written before it carried a key id: base64(iv + AES/GCM ciphertext). */
	private static String gcm(byte[] key, String plain) throws Exception {
		byte[] iv = new byte[12];
		new SecureRandom().nextBytes(iv);
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
		byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
		return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
	}
}
