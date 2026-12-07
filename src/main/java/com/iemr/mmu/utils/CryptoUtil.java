package com.iemr.mmu.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Encrypts / decrypts diagnostic-document files on the shared filesystem.
 *
 * Formats:
 * <ul>
 * <li><b>Legacy</b>: FLW-API's own scheme (AES/ECB/PKCS5Padding with the source-defined key), used by every
 * file FLW-API writes. Always readable here. New files are written in it only when
 * {@code clinical.documents.legacy-encryption-writes=true}, a deliberate rollout choice for camps whose
 * FLW-API must still read the files MMU writes.</li>
 * <li><b>Managed</b> ({@value #MANAGED_PREFIX}&lt;keyId&gt;:...): AES/GCM with the deployment key from
 * {@code clinical.documents.encryption-key} (base64 of 16/24/32 random bytes). The default for new files.
 * keyId (a hash of the key, not the key) names the key a file was written with, so a reader picks the
 * matching key.</li>
 * <li><b>Managed v1</b> ({@value #MANAGED_V1_PREFIX}...): the managed format before it carried a key id;
 * read with each configured key in turn.</li>
 * </ul>
 * Changing the key: set the new key in {@code clinical.documents.encryption-key} and move the old one to
 * {@code clinical.documents.previous-encryption-keys} (comma-separated). New files use the new key; files
 * written under any listed key stay readable, so nothing has to be re-encrypted before the switch.
 *
 * With neither a key nor the legacy opt-in, nothing new can be encrypted: uploads fail with a clear error
 * (see {@link #checkCanEncrypt()}) instead of silently using the key published in the source.
 */
@Service
public class CryptoUtil {

	private static final Logger logger = LoggerFactory.getLogger(CryptoUtil.class);
	private static final String ALGORITHM = "AES";
	private static final String SECRET_KEY = "dev-envro-secret"; // legacy key, for reading existing files

	static final String MANAGED_PREFIX = "AMRITv3:";
	static final String MANAGED_V1_PREFIX = "AMRITv2:";
	private static final int GCM_IV_LENGTH = 12;
	private static final int GCM_TAG_BITS = 128;
	private static final SecureRandom RANDOM = new SecureRandom();

	/** The file cannot be decrypted because the key it needs is not configured here (not damaged). */
	public static class KeyUnavailableException extends Exception {
		public KeyUnavailableException(String message) {
			super(message);
		}
	}

	/** The file is damaged: the key that wrote it is here, but its content does not decrypt. */
	public static class CorruptedDataException extends Exception {
		public CorruptedDataException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	@Value("${clinical.documents.encryption-key:}")
	private String configuredKey;

	@Value("${clinical.documents.previous-encryption-keys:}")
	private String previousKeys;

	@Value("${clinical.documents.legacy-encryption-writes:false}")
	private boolean legacyWrites;

	private SecretKey managedKey;
	private String managedKeyId;
	/** Every key files may have been written with, by key id: the current one first. */
	private final Map<String, SecretKey> readKeys = new LinkedHashMap<>();

	public CryptoUtil() {
	}

	/** For tests: base64 key (or null/blank for none), previous keys, and the legacy-writes opt-in. */
	CryptoUtil(String base64Key, String previousBase64Keys, boolean legacyWrites) {
		this.configuredKey = base64Key;
		this.previousKeys = previousBase64Keys;
		this.legacyWrites = legacyWrites;
		init();
	}

	/** For tests: base64 key, or null/blank for none (then nothing new can be encrypted). */
	CryptoUtil(String base64Key) {
		this(base64Key, null, false);
	}

	@PostConstruct
	void init() {
		readKeys.clear();
		managedKey = null;
		managedKeyId = null;
		if (configuredKey != null && !configuredKey.isBlank()) {
			managedKey = parseKey(configuredKey, "clinical.documents.encryption-key");
			managedKeyId = keyId(managedKey);
			readKeys.put(managedKeyId, managedKey);
		}
		if (previousKeys != null && !previousKeys.isBlank()) {
			for (String previous : previousKeys.split(",")) {
				if (!previous.isBlank()) {
					SecretKey key = parseKey(previous, "clinical.documents.previous-encryption-keys");
					readKeys.putIfAbsent(keyId(key), key);
				}
			}
		}
		if (managedKey == null) {
			if (legacyWrites) {
				logger.warn("clinical.documents.encryption-key is not set and legacy-encryption-writes is on: new "
						+ "documents use the legacy file encryption");
			} else {
				logger.warn("clinical.documents.encryption-key is not set: document uploads are refused until it is "
						+ "set (or clinical.documents.legacy-encryption-writes=true is chosen deliberately)");
			}
		}
	}

	private static SecretKey parseKey(String base64, String property) {
		byte[] key;
		try {
			key = Base64.getDecoder().decode(base64.trim());
		} catch (IllegalArgumentException e) {
			throw new IllegalStateException(property + " must be base64");
		}
		if (key.length != 16 && key.length != 24 && key.length != 32) {
			throw new IllegalStateException(property + " must decode to 16, 24 or 32 bytes");
		}
		return new SecretKeySpec(key, ALGORITHM);
	}

	/** Identifies a key without revealing it: the first 8 bytes of its SHA-256, in hex. */
	private static String keyId(SecretKey key) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getEncoded());
			return HexFormat.of().formatHex(digest, 0, 8);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Throws when new files cannot be encrypted here: no managed key and no legacy opt-in. Called before
	 * an upload is accepted, so nothing is read or staged for an upload that could not be saved.
	 */
	public void checkCanEncrypt() {
		if (managedKey == null && !legacyWrites) {
			throw new IllegalStateException("Document encryption is not configured on this server: set "
					+ "clinical.documents.encryption-key (or clinical.documents.legacy-encryption-writes=true)");
		}
	}

	/**
	 * Encrypts with the deployment key (managed format). Without one, and only with the legacy opt-in, the
	 * inverse of the legacy {@link #decrypt(String)}: the same extra length-suffix padding FLW-API adds before
	 * AES/ECB/PKCS5Padding, so files written here are read back exactly like FLW-written ones. Otherwise null.
	 */
	public String encrypt(String plainValue) {
		try {
			if (managedKey != null) {
				return MANAGED_PREFIX + managedKeyId + ":" + encryptManaged(plainValue);
			}
			if (!legacyWrites) {
				logger.error("Not encrypting diagnostic document: clinical.documents.encryption-key is not set");
				return null;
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

	private static String decryptManaged(SecretKey key, byte[] all) throws Exception {
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, all, 0, GCM_IV_LENGTH));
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

	/** Reads every format; null when it cannot (see {@link #decryptOrExplain} for why). */
	public String decrypt(String encryptedValue) {
		try {
			return decryptOrExplain(encryptedValue);
		} catch (Exception e) {
			logger.error("Exception while decrypting diagnostic document: {}", e.getMessage());
			return null;
		}
	}

	/**
	 * Like {@link #decrypt} but tells a missing key (KeyUnavailableException: the data may be intact, so keep
	 * it) from damaged data (CorruptedDataException). A managed-v1 file that no configured key opens is
	 * reported as a missing key, since without a key id the two cannot be told apart.
	 */
	public String decryptOrExplain(String encryptedValue) throws KeyUnavailableException, CorruptedDataException {
		if (encryptedValue == null) {
			throw new CorruptedDataException("no data", null);
		}
		if (encryptedValue.startsWith(MANAGED_PREFIX)) {
			String rest = encryptedValue.substring(MANAGED_PREFIX.length());
			int colon = rest.indexOf(':');
			if (colon <= 0) {
				throw new CorruptedDataException("managed file without a key id", null);
			}
			String id = rest.substring(0, colon);
			SecretKey key = readKeys.get(id);
			if (key == null) {
				throw new KeyUnavailableException("file was encrypted with key " + id + ", which is not configured "
						+ "(clinical.documents.encryption-key / previous-encryption-keys)");
			}
			try {
				return decryptManaged(key, Base64.getDecoder().decode(rest.substring(colon + 1)));
			} catch (Exception e) {
				throw new CorruptedDataException("managed file does not decrypt with its own key", e);
			}
		}
		if (encryptedValue.startsWith(MANAGED_V1_PREFIX)) {
			byte[] all;
			try {
				all = Base64.getDecoder().decode(encryptedValue.substring(MANAGED_V1_PREFIX.length()));
			} catch (IllegalArgumentException e) {
				throw new CorruptedDataException("managed file is not valid base64", e);
			}
			for (SecretKey key : readKeys.values()) {
				try {
					return decryptManaged(key, all);
				} catch (AEADBadTagException e) {
					// not this key (or damaged): try the next one
				} catch (Exception e) {
					throw new CorruptedDataException("managed file could not be decrypted", e);
				}
			}
			throw new KeyUnavailableException(readKeys.isEmpty()
					? "file uses the managed format but clinical.documents.encryption-key is not set"
					: "no configured key opens this file (clinical.documents.encryption-key / previous-encryption-keys)");
		}
		try {
			SecretKey secretKey = new SecretKeySpec(SECRET_KEY.getBytes(StandardCharsets.UTF_8), ALGORITHM);
			Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
			cipher.init(Cipher.DECRYPT_MODE, secretKey);
			byte[] decryptedBytes = cipher.doFinal(Base64.getDecoder().decode(encryptedValue));
			return removePadding(new String(decryptedBytes, StandardCharsets.UTF_8));
		} catch (Exception e) {
			// the legacy key is fixed in the source, so it is always available: the data is damaged
			throw new CorruptedDataException("legacy file could not be decrypted", e);
		}
	}

	private String removePadding(String value) {
		int paddingLength = value.charAt(value.length() - 1);
		return value.substring(0, value.length() - paddingLength);
	}
}
