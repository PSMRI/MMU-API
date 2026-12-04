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
package com.iemr.mmu.service.clinicaldocument;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Iterator;
import java.util.UUID;

import javax.imageio.IIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/***
 * @purpose Minimal DICOM support for camp clinical-document uploads (FR-20 / FR-21), written
 *          without an external toolkit:
 *          <ul>
 *          <li>{@link #detect(byte[])} - identifies DICOM / JPEG / PNG / PDF by content, not
 *          by file name.</li>
 *          <li>{@link #toSecondaryCapture} - wraps a JPEG/PNG export as an uncompressed DICOM
 *          Secondary Capture image (Explicit VR Little Endian) carrying the Beneficiary ID and
 *          study details in its header.</li>
 *          <li>{@link #readPatientId(byte[])} - reads (0010,0020) Patient ID from an uploaded
 *          DICOM file so a mismatch with the selected beneficiary can be warned about.</li>
 *          </ul>
 */
public final class DicomUtil {

	public static final String SECONDARY_CAPTURE_SOP_CLASS_UID = "1.2.840.10008.5.1.4.1.1.7";
	public static final String DICOM_CONTENT_TYPE = "application/dicom";

	static final String EXPLICIT_VR_LITTLE_ENDIAN = "1.2.840.10008.1.2.1";
	static final String IMPLICIT_VR_LITTLE_ENDIAN = "1.2.840.10008.1.2";
	static final String IMPLEMENTATION_CLASS_UID = uidFrom(
			UUID.nameUUIDFromBytes("AMRIT-MMU-API-DICOM".getBytes(StandardCharsets.UTF_8)));
	static final String IMPLEMENTATION_VERSION_NAME = "AMRIT_MMU_1";

	private static final int PREAMBLE_LENGTH = 128;
	private static final long PATIENT_ID_TAG = 0x00100020L;
	private static final long UNDEFINED_LENGTH = 0xFFFFFFFFL;
	private static final int ITEM = 0xFFFEE000;
	private static final int ITEM_DELIMITATION = 0xFFFEE00D;
	private static final int SEQUENCE_DELIMITATION = 0xFFFEE0DD;
	private static final int MAX_NESTING = 32;
	/** 40 MP covers any CR/DR export (a 43x43 cm detector is ~9 MP) with room to spare. */
	static final long MAX_IMAGE_PIXELS = 40_000_000L;
	/** Largest Secondary Capture toSecondaryCapture can write: 8-bit RGB (3 bytes/pixel, the widest
	 * case) at MAX_IMAGE_PIXELS, plus room for the file meta and dataset headers. */
	static final long MAX_SECONDARY_CAPTURE_BYTES = MAX_IMAGE_PIXELS * 3 + 1024L * 1024;

	private static final DateTimeFormatter DA = DateTimeFormatter.ofPattern("yyyyMMdd");
	private static final DateTimeFormatter TM = DateTimeFormatter.ofPattern("HHmmss");

	public enum FileType {
		DICOM, JPEG, PNG, PDF, UNKNOWN
	}

	/***
	 * @purpose Study/patient details written into the header of a converted image. One
	 *          instance is shared by every file of the same upload so they land in one
	 *          study/series.
	 */
	public static final class StudyInfo {
		final String patientId;
		final String patientName;
		final LocalDate birthDate;
		final String sex;
		final String bodyPart;
		final String viewPosition;
		final String studyDescription;
		final String clinicalNotes;
		final String studyInstanceUid;
		final String seriesInstanceUid;
		final LocalDateTime studyDateTime;

		public StudyInfo(String patientId, String patientName, LocalDate birthDate, String sex, String bodyPart,
				String viewPosition, String studyDescription, String clinicalNotes, String studyInstanceUid,
				String seriesInstanceUid, LocalDateTime studyDateTime) {
			this.patientId = patientId;
			this.patientName = patientName;
			this.birthDate = birthDate;
			this.sex = sex;
			this.bodyPart = bodyPart;
			this.viewPosition = viewPosition;
			this.studyDescription = studyDescription;
			this.clinicalNotes = clinicalNotes;
			this.studyInstanceUid = studyInstanceUid;
			this.seriesInstanceUid = seriesInstanceUid;
			this.studyDateTime = studyDateTime;
		}
	}

	private DicomUtil() {
	}

	// ------------------------------------------------------------------ detection

	public static FileType detect(byte[] data) {
		if (data == null) {
			return FileType.UNKNOWN;
		}
		if (data.length >= PREAMBLE_LENGTH + 4 && data[128] == 'D' && data[129] == 'I' && data[130] == 'C'
				&& data[131] == 'M') {
			return FileType.DICOM;
		}
		if (data.length >= 3 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
			return FileType.JPEG;
		}
		if (data.length >= 8 && (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
				&& data[4] == 0x0D && data[5] == 0x0A && data[6] == 0x1A && data[7] == 0x0A) {
			return FileType.PNG;
		}
		if (data.length >= 5 && data[0] == '%' && data[1] == 'P' && data[2] == 'D' && data[3] == 'F'
				&& data[4] == '-') {
			return FileType.PDF;
		}
		return FileType.UNKNOWN;
	}

	/***
	 * @return a fresh globally-unique DICOM UID under the UUID-derived "2.25" root.
	 */
	public static String newUid() {
		return uidFrom(UUID.randomUUID());
	}

	static String uidFrom(UUID uuid) {
		ByteBuffer buffer = ByteBuffer.allocate(16);
		buffer.putLong(uuid.getMostSignificantBits());
		buffer.putLong(uuid.getLeastSignificantBits());
		return "2.25." + new BigInteger(1, buffer.array()).toString();
	}

	// ------------------------------------------------------------------ JPEG/PNG -> DICOM

	/***
	 * @purpose Decodes a JPEG/PNG and writes it as an uncompressed Secondary Capture DICOM
	 *          file. Grayscale images stay MONOCHROME2 (8 or 16 bit, so 16-bit PNG exports
	 *          keep their full depth); everything else becomes 8-bit RGB. Alpha is dropped.
	 */
	public static byte[] toSecondaryCapture(byte[] imageBytes, StudyInfo study, int instanceNumber)
			throws IOException {
		BufferedImage image = decodeWithinLimits(imageBytes);
		int rows = image.getHeight();
		int columns = image.getWidth();

		Raster raster = image.getRaster();
		boolean gray = image.getColorModel().getColorSpace().getType() == ColorSpace.TYPE_GRAY;
		int sampleBits = raster.getSampleModel().getSampleSize(0);

		int samplesPerPixel;
		int bitsAllocated;
		byte[] pixelData;
		if (gray && sampleBits == 16) {
			samplesPerPixel = 1;
			bitsAllocated = 16;
			pixelData = new byte[rows * columns * 2];
			int i = 0;
			for (int y = 0; y < rows; y++) {
				for (int x = 0; x < columns; x++) {
					int value = raster.getSample(x, y, 0);
					pixelData[i++] = (byte) value;
					pixelData[i++] = (byte) (value >> 8);
				}
			}
		} else if (gray && sampleBits <= 8) {
			samplesPerPixel = 1;
			bitsAllocated = 8;
			int max = (1 << sampleBits) - 1;
			pixelData = new byte[rows * columns];
			int i = 0;
			for (int y = 0; y < rows; y++) {
				for (int x = 0; x < columns; x++) {
					int value = raster.getSample(x, y, 0);
					pixelData[i++] = (byte) (max == 255 ? value : value * 255 / max);
				}
			}
		} else {
			samplesPerPixel = 3;
			bitsAllocated = 8;
			pixelData = new byte[rows * columns * 3];
			int i = 0;
			for (int y = 0; y < rows; y++) {
				for (int x = 0; x < columns; x++) {
					int rgb = image.getRGB(x, y);
					pixelData[i++] = (byte) (rgb >> 16);
					pixelData[i++] = (byte) (rgb >> 8);
					pixelData[i++] = (byte) rgb;
				}
			}
		}

		String sopInstanceUid = newUid();
		LocalDateTime now = LocalDateTime.now();
		LocalDateTime studyTime = study.studyDateTime != null ? study.studyDateTime : now;

		DicomWriter ds = new DicomWriter();
		ds.string(0x0008, 0x0005, "CS", "ISO_IR 192");
		ds.string(0x0008, 0x0008, "CS", "DERIVED\\SECONDARY");
		ds.string(0x0008, 0x0012, "DA", now.format(DA));
		ds.string(0x0008, 0x0013, "TM", now.format(TM));
		ds.string(0x0008, 0x0016, "UI", SECONDARY_CAPTURE_SOP_CLASS_UID);
		ds.string(0x0008, 0x0018, "UI", sopInstanceUid);
		ds.string(0x0008, 0x0020, "DA", studyTime.format(DA));
		ds.string(0x0008, 0x0030, "TM", studyTime.format(TM));
		ds.string(0x0008, 0x0050, "SH", "");
		ds.string(0x0008, 0x0060, "CS", "OT");
		ds.string(0x0008, 0x0064, "CS", "WSD");
		ds.string(0x0008, 0x0090, "PN", "");
		ds.string(0x0008, 0x1030, "LO", text(study.studyDescription, 64));
		ds.string(0x0008, 0x103E, "LO", text(join(study.bodyPart, study.viewPosition), 64));
		ds.string(0x0010, 0x0010, "PN", text(study.patientName, 64));
		ds.string(0x0010, 0x0020, "LO", text(study.patientId, 64));
		ds.string(0x0010, 0x0030, "DA", study.birthDate != null ? study.birthDate.format(DA) : "");
		ds.string(0x0010, 0x0040, "CS", study.sex != null ? study.sex : "");
		if (study.bodyPart != null && !study.bodyPart.isBlank()) {
			ds.string(0x0018, 0x0015, "CS", codeString(study.bodyPart));
		}
		if (study.viewPosition != null && !study.viewPosition.isBlank()) {
			ds.string(0x0018, 0x5101, "CS", codeString(study.viewPosition));
		}
		ds.string(0x0020, 0x000D, "UI", study.studyInstanceUid);
		ds.string(0x0020, 0x000E, "UI", study.seriesInstanceUid);
		ds.string(0x0020, 0x0010, "SH", "");
		ds.string(0x0020, 0x0011, "IS", "1");
		ds.string(0x0020, 0x0013, "IS", Integer.toString(instanceNumber));
		ds.string(0x0020, 0x0020, "CS", "");
		if (study.clinicalNotes != null && !study.clinicalNotes.isBlank()) {
			ds.string(0x0020, 0x4000, "LT", truncate(study.clinicalNotes, 10240));
		}
		ds.us(0x0028, 0x0002, samplesPerPixel);
		ds.string(0x0028, 0x0004, "CS", samplesPerPixel == 1 ? "MONOCHROME2" : "RGB");
		if (samplesPerPixel == 3) {
			ds.us(0x0028, 0x0006, 0);
		}
		ds.us(0x0028, 0x0010, rows);
		ds.us(0x0028, 0x0011, columns);
		ds.us(0x0028, 0x0100, bitsAllocated);
		ds.us(0x0028, 0x0101, bitsAllocated);
		ds.us(0x0028, 0x0102, bitsAllocated - 1);
		ds.us(0x0028, 0x0103, 0);
		ds.element(0x7FE0, 0x0010, bitsAllocated == 16 ? "OW" : "OB", pixelData);

		DicomWriter meta = new DicomWriter();
		meta.element(0x0002, 0x0001, "OB", new byte[] { 0x00, 0x01 });
		meta.string(0x0002, 0x0002, "UI", SECONDARY_CAPTURE_SOP_CLASS_UID);
		meta.string(0x0002, 0x0003, "UI", sopInstanceUid);
		meta.string(0x0002, 0x0010, "UI", EXPLICIT_VR_LITTLE_ENDIAN);
		meta.string(0x0002, 0x0012, "UI", IMPLEMENTATION_CLASS_UID);
		meta.string(0x0002, 0x0013, "SH", IMPLEMENTATION_VERSION_NAME);
		byte[] metaBytes = meta.toByteArray();

		DicomWriter groupLength = new DicomWriter();
		groupLength.ul(0x0002, 0x0000, metaBytes.length);

		ByteArrayOutputStream out = new ByteArrayOutputStream(PREAMBLE_LENGTH + 4 + metaBytes.length
				+ pixelData.length + 2048);
		out.write(new byte[PREAMBLE_LENGTH]);
		out.write(new byte[] { 'D', 'I', 'C', 'M' });
		out.write(groupLength.toByteArray());
		out.write(metaBytes);
		out.write(ds.toByteArray());
		return out.toByteArray();
	}

	/***
	 * @purpose Reads the declared dimensions from the header first and refuses oversized
	 *          images before any pixels are decoded - a few-KB PNG can declare a size that
	 *          would exhaust the heap (decompression bomb).
	 */
	static BufferedImage decodeWithinLimits(byte[] imageBytes) throws IOException {
		try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(imageBytes))) {
			Iterator<ImageReader> readers = input != null ? ImageIO.getImageReaders(input) : null;
			if (readers == null || !readers.hasNext()) {
				throw new IOException("Image could not be decoded");
			}
			ImageReader reader = readers.next();
			try {
				reader.setInput(input, true, true);
				int width = reader.getWidth(0);
				int height = reader.getHeight(0);
				if (width <= 0 || height <= 0 || width > 0xFFFF || height > 0xFFFF
						|| (long) width * height > MAX_IMAGE_PIXELS) {
					throw new IOException("Image dimensions " + width + "x" + height + " are not supported (max "
							+ MAX_IMAGE_PIXELS / 1_000_000 + " megapixels)");
				}
				BufferedImage image = reader.read(0);
				if (image == null) {
					throw new IOException("Image could not be decoded");
				}
				return image;
			} finally {
				reader.dispose();
			}
		} catch (IIOException e) {
			throw new IOException("Image could not be decoded: " + e.getMessage(), e);
		}
	}

	private static String join(String a, String b) {
		boolean hasA = a != null && !a.isBlank();
		boolean hasB = b != null && !b.isBlank();
		if (hasA && hasB) {
			return a.trim() + " " + b.trim();
		}
		return hasA ? a.trim() : hasB ? b.trim() : "";
	}

	/** LO/SH/PN text: no backslash (DICOM value separator), no control chars, bounded length. */
	static String text(String value, int maxLength) {
		if (value == null) {
			return "";
		}
		String cleaned = value.replace('\\', '/').replaceAll("[\\p{Cntrl}]", " ").trim();
		return truncate(cleaned, maxLength);
	}

	/** CS values: upper-case A-Z, 0-9, space and underscore only, at most 16 chars. */
	static String codeString(String value) {
		String cleaned = value.trim().toUpperCase().replaceAll("[^A-Z0-9 _]", "_");
		return truncate(cleaned, 16).trim();
	}

	private static String truncate(String value, int maxLength) {
		return value.length() <= maxLength ? value : value.substring(0, maxLength);
	}

	/***
	 * @purpose Explicit VR Little Endian element writer. Elements must be added in ascending
	 *          tag order, as DICOM requires.
	 */
	static final class DicomWriter {
		private final ByteArrayOutputStream out = new ByteArrayOutputStream();

		void string(int group, int elementNumber, String vr, String value) {
			byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
			if (bytes.length % 2 != 0) {
				byte[] padded = new byte[bytes.length + 1];
				System.arraycopy(bytes, 0, padded, 0, bytes.length);
				padded[bytes.length] = (byte) ("UI".equals(vr) ? 0x00 : ' ');
				bytes = padded;
			}
			element(group, elementNumber, vr, bytes);
		}

		void us(int group, int elementNumber, int value) {
			element(group, elementNumber, "US", new byte[] { (byte) value, (byte) (value >> 8) });
		}

		void ul(int group, int elementNumber, long value) {
			element(group, elementNumber, "UL", ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
					.putInt((int) value).array());
		}

		void element(int group, int elementNumber, String vr, byte[] value) {
			byte[] bytes = value;
			if (bytes.length % 2 != 0) {
				byte[] padded = new byte[bytes.length + 1];
				System.arraycopy(bytes, 0, padded, 0, bytes.length);
				bytes = padded;
			}
			writeShort(group);
			writeShort(elementNumber);
			out.write(vr.charAt(0));
			out.write(vr.charAt(1));
			if (isLongVr(vr)) {
				writeShort(0);
				writeInt(bytes.length);
			} else {
				if (bytes.length > 0xFFFF) {
					throw new IllegalArgumentException("Value too long for VR " + vr);
				}
				writeShort(bytes.length);
			}
			out.write(bytes, 0, bytes.length);
		}

		private void writeShort(int value) {
			out.write(value & 0xFF);
			out.write((value >> 8) & 0xFF);
		}

		private void writeInt(int value) {
			writeShort(value & 0xFFFF);
			writeShort((value >> 16) & 0xFFFF);
		}

		byte[] toByteArray() {
			return out.toByteArray();
		}
	}

	static boolean isLongVr(String vr) {
		switch (vr) {
		case "OB":
		case "OD":
		case "OF":
		case "OL":
		case "OV":
		case "OW":
		case "SQ":
		case "SV":
		case "UC":
		case "UN":
		case "UR":
		case "UT":
		case "UV":
			return true;
		default:
			return false;
		}
	}

	// ------------------------------------------------------------------ Patient ID reader

	/***
	 * @return the (0010,0020) Patient ID of a DICOM Part-10 file, or null when absent or the
	 *         file cannot be parsed (unsupported transfer syntax, truncated, malformed).
	 */
	public static String readPatientId(byte[] data) {
		try {
			if (detect(data) != FileType.DICOM) {
				return null;
			}
			int pos = PREAMBLE_LENGTH + 4;
			String transferSyntax = null;
			// File meta group (0002) is always Explicit VR Little Endian.
			while (pos + 8 <= data.length && u16(data, pos) == 0x0002) {
				int element = u16(data, pos + 2);
				String vr = new String(data, pos + 4, 2, StandardCharsets.US_ASCII);
				long length;
				int header;
				if (isLongVr(vr)) {
					length = u32(data, pos + 8);
					header = 12;
				} else {
					length = u16(data, pos + 6);
					header = 8;
				}
				if (element == 0x0010) {
					transferSyntax = new String(data, pos + header, (int) length, StandardCharsets.US_ASCII)
							.replace("\0", "").trim();
				}
				pos = advance(pos, header, length, data.length);
			}
			boolean explicit;
			if (IMPLICIT_VR_LITTLE_ENDIAN.equals(transferSyntax)) {
				explicit = false;
			} else if (transferSyntax != null && (transferSyntax.equals("1.2.840.10008.1.2.2")
					|| transferSyntax.equals("1.2.840.10008.1.2.1.99"))) {
				return null; // big endian / deflated: not supported by this reader
			} else {
				explicit = true;
			}

			while (pos + 8 <= data.length) {
				long tag = ((long) u16(data, pos) << 16) | u16(data, pos + 2);
				if (tag > PATIENT_ID_TAG) {
					return null;
				}
				long[] lengthAndHeader = elementLength(data, pos, explicit);
				long length = lengthAndHeader[0];
				int header = (int) lengthAndHeader[1];
				if (tag == PATIENT_ID_TAG) {
					if (length == UNDEFINED_LENGTH || pos + header + length > data.length) {
						return null;
					}
					String value = new String(data, pos + header, (int) length, StandardCharsets.UTF_8)
							.replace("\0", "").trim();
					return value.isEmpty() ? null : value;
				}
				pos = length == UNDEFINED_LENGTH ? skipUndefinedSequence(data, pos + header, explicit, 0)
						: advance(pos, header, length, data.length);
			}
			return null;
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static long[] elementLength(byte[] data, int pos, boolean explicit) {
		if (!explicit) {
			return new long[] { u32(data, pos + 4), 8 };
		}
		String vr = new String(data, pos + 4, 2, StandardCharsets.US_ASCII);
		if (isLongVr(vr)) {
			return new long[] { u32(data, pos + 8), 12 };
		}
		return new long[] { u16(data, pos + 6), 8 };
	}

	/** Skips the items of an undefined-length sequence; returns the position after its delimiter. */
	private static int skipUndefinedSequence(byte[] data, int pos, boolean explicit, int depth) {
		checkDepth(depth);
		while (pos + 8 <= data.length) {
			int tag = (u16(data, pos) << 16) | u16(data, pos + 2);
			long length = u32(data, pos + 4);
			if (tag == SEQUENCE_DELIMITATION) {
				return pos + 8;
			}
			if (tag != ITEM) {
				throw new IllegalStateException("Unexpected tag inside sequence");
			}
			pos = length == UNDEFINED_LENGTH ? skipUndefinedItem(data, pos + 8, explicit, depth + 1)
					: advance(pos, 8, length, data.length);
		}
		throw new IllegalStateException("Unterminated sequence");
	}

	/** Skips the elements of an undefined-length item; returns the position after its delimiter. */
	private static int skipUndefinedItem(byte[] data, int pos, boolean explicit, int depth) {
		checkDepth(depth);
		while (pos + 8 <= data.length) {
			int tag = (u16(data, pos) << 16) | u16(data, pos + 2);
			if (tag == ITEM_DELIMITATION) {
				return pos + 8;
			}
			long[] lengthAndHeader = elementLength(data, pos, explicit);
			long length = lengthAndHeader[0];
			int header = (int) lengthAndHeader[1];
			pos = length == UNDEFINED_LENGTH ? skipUndefinedSequence(data, pos + header, explicit, depth + 1)
					: advance(pos, header, length, data.length);
		}
		throw new IllegalStateException("Unterminated item");
	}

	private static void checkDepth(int depth) {
		if (depth > MAX_NESTING) {
			throw new IllegalStateException("Sequence nesting too deep");
		}
	}

	private static int advance(int pos, int header, long length, int limit) {
		long next = (long) pos + header + length;
		if (next > limit) {
			throw new IllegalStateException("Element runs past end of file");
		}
		return (int) next;
	}

	private static int u16(byte[] data, int pos) {
		return (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
	}

	private static long u32(byte[] data, int pos) {
		return (data[pos] & 0xFFL) | ((data[pos + 1] & 0xFFL) << 8) | ((data[pos + 2] & 0xFFL) << 16)
				| ((data[pos + 3] & 0xFFL) << 24);
	}
}
