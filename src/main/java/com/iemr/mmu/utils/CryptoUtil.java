package com.iemr.mmu.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts / decrypts diagnostic-document files on the shared filesystem.
 *
 * Two formats:
 * <ul>
 * <li><b>Legacy</b>: FLW-API's own scheme (AES/ECB/PKCS5Padding with the source-defined key), used by every
 * file FLW-API writes. Always readable here.</li>
 * <li><b>Managed</b> ({@value #MANAGED_PREFIX}...): AES/GCM with the deployment key from
 * {@code clinical.documents.encryption-key} (base64 of 16/24/32 random bytes). Used for new files only when
 * that key is configured; the prefix tells {@link #decrypt} which key and scheme to use, so every reader
 * (download, chunk assembly, S3 push) handles both formats.</li>
 * </ul>
 * With no key configured new files are written in the legacy format, exactly as before. Set the key only
 * once FLW-API can also read the managed format, since FLW-API's document download reads files MMU writes.
 */
@Service
public class CryptoUtil {

	private static final Logger logger = LoggerFactory.getLogger(CryptoUtil.class);
	private static final String ALGORITHM = "AES";
	private static final String SECRET_KEY = "dev-envro-secret"; // legacy key, for reading existing files

	static final String MANAGED_PREFIX = "AMRITv2:";
	private static final int GCM_IV_LENGTH = 12;
	private static final int GCM_TAG_BITS = 128;
	private static final SecureRandom RANDOM = new SecureRandom();

	@Value("${clinical.documents.encryption-key:}")
	private String configuredKey;

	private SecretKey managedKey;

	public CryptoUtil() {
	}

	/** For tests: base64 key, or null/blank for legacy-only. */
	CryptoUtil(String base64Key) {
		this.configuredKey = base64Key;
		init();
	}

	@PostConstruct
	void init() {
		if (configuredKey == null || configuredKey.isBlank()) {
			managedKey = null;
			logger.warn("clinical.documents.encryption-key is not set: new documents use the legacy file encryption");
			return;
		}
		byte[] key;
		try {
			key = Base64.getDecoder().decode(configuredKey.trim());
		} catch (IllegalArgumentException e) {
			throw new IllegalStateException("clinical.documents.encryption-key must be base64");
		}
		if (key.length != 16 && key.length != 24 && key.length != 32) {
			throw new IllegalStateException("clinical.documents.encryption-key must decode to 16, 24 or 32 bytes");
		}
		managedKey = new SecretKeySpec(key, ALGORITHM);
	}

	/**
	 * Encrypts with the deployment key (managed format) when one is configured; otherwise the inverse of
	 * the legacy {@link #decrypt(String)}: the same extra length-suffix padding FLW-API adds before
	 * AES/ECB/PKCS5Padding, so files written here are read back exactly like FLW-written ones.
	 */
	public String encrypt(String plainValue) {
		try {
			if (managedKey != null) {
				return MANAGED_PREFIX + encryptManaged(plainValue);
			}
			SecretKey secretKey = new SecretKeySpec(SECRET_KEY.getBytes(StandardCharsets.UTF_8), ALGORITHM);
			Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
			cipher.init(Cipher.ENCRYPT_MODE, secretKey);
			byte[] encryptedBytes = cipher.doFinal(addPadding(plainValue).getBytes(StandardCharsets.UTF_8));
			return Base64.getEncoder().encodeToString(encryptedBytes);
		} catch (Exception e) {
			logger.error("Exception while encrypting diagnostic document", e);
			return null;
		}
	}

	private String encryptManaged(String plainValue) throws Exception {
		byte[] iv = new byte[GCM_IV_LENGTH];
		RANDOM.nextBytes(iv);
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.ENCRYPT_MODE, managedKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
		byte[] cipherText = cipher.doFinal(plainValue.getBytes(StandardCharsets.UTF_8));
		return Base64.getEncoder()
				.encodeToString(ByteBuffer.allocate(iv.length + cipherText.length).put(iv).put(cipherText).array());
	}

	private String decryptManaged(String encoded) throws Exception {
		if (managedKey == null) {
			throw new IllegalStateException("file uses the managed format but clinical.documents.encryption-key is not set");
		}
		byte[] all = Base64.getDecoder().decode(encoded);
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.DECRYPT_MODE, managedKey, new GCMParameterSpec(GCM_TAG_BITS, all, 0, GCM_IV_LENGTH));
		return new String(cipher.doFinal(all, GCM_IV_LENGTH, all.length - GCM_IV_LENGTH), StandardCharsets.UTF_8);
	}

	private String addPadding(String value) {
		int paddingLength = 16 - (value.length() % 16);
		StringBuilder padded = new StringBuilder(value.length() + paddingLength).append(value);
		for (int i = 0; i < paddingLength; i++) {
			padded.append((char) paddingLength);
		}
		return padded.toString();
	}

	/** Reads both formats: managed (prefixed) with the deployment key, anything else with the legacy key. */
	public String decrypt(String encryptedValue) {
		try {
			if (encryptedValue != null && encryptedValue.startsWith(MANAGED_PREFIX)) {
				return decryptManaged(encryptedValue.substring(MANAGED_PREFIX.length()));
			}
			SecretKey secretKey = new SecretKeySpec(SECRET_KEY.getBytes(StandardCharsets.UTF_8), ALGORITHM);
			Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
			cipher.init(Cipher.DECRYPT_MODE, secretKey);
			byte[] decryptedBytes = cipher.doFinal(Base64.getDecoder().decode(encryptedValue));
			return removePadding(new String(decryptedBytes, StandardCharsets.UTF_8));
		} catch (Exception e) {
			logger.error("Exception while decrypting diagnostic document", e);
			return null;
		}
	}

	private String removePadding(String value) {
		int paddingLength = value.charAt(value.length() - 1);
		return value.substring(0, value.length() - paddingLength);
	}
}
