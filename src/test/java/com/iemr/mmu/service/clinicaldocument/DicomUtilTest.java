package com.iemr.mmu.service.clinicaldocument;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.iemr.mmu.service.clinicaldocument.DicomUtil.FileType;

class DicomUtilTest {

	private static DicomUtil.StudyInfo study() {
		return new DicomUtil.StudyInfo("123456789012", "SHARMA^RAVI^", LocalDate.of(1990, 5, 17), "M", "Chest",
				"PA", "XRAY", "Cough for 3 weeks", DicomUtil.newUid(), DicomUtil.newUid(),
				LocalDateTime.of(2026, 11, 23, 10, 30));
	}

	// ------------------------------------------------------------------ detection

	@Test
	void detectsTypesByContent() throws IOException {
		assertEquals(FileType.JPEG, DicomUtil.detect(image("jpg", BufferedImage.TYPE_INT_RGB)));
		assertEquals(FileType.PNG, DicomUtil.detect(image("png", BufferedImage.TYPE_BYTE_GRAY)));
		assertEquals(FileType.PDF, DicomUtil.detect("%PDF-1.7\n...".getBytes(StandardCharsets.US_ASCII)));
		assertEquals(FileType.DICOM,
				DicomUtil.detect(DicomUtil.toSecondaryCapture(image("png", BufferedImage.TYPE_BYTE_GRAY), study(), 1)));
		assertEquals(FileType.UNKNOWN, DicomUtil.detect("hello".getBytes(StandardCharsets.US_ASCII)));
		assertEquals(FileType.UNKNOWN, DicomUtil.detect(null));
	}

	@Test
	void uidsAreValidAndUnique() {
		String uid = DicomUtil.newUid();
		assertTrue(uid.matches("2\\.25\\.[1-9][0-9]*"), uid);
		assertTrue(uid.length() <= 64);
		assertTrue(!uid.equals(DicomUtil.newUid()));
		assertTrue(DicomUtil.IMPLEMENTATION_CLASS_UID.matches("2\\.25\\.[1-9][0-9]*"));
	}

	// ------------------------------------------------------------------ conversion

	@Test
	void rgbJpegBecomesWellFormedRgbSecondaryCapture() throws IOException {
		byte[] dicom = DicomUtil.toSecondaryCapture(image("jpg", BufferedImage.TYPE_INT_RGB), study(), 3);
		Map<String, Object> e = parse(dicom);

		assertEquals(DicomUtil.EXPLICIT_VR_LITTLE_ENDIAN, e.get("00020010"));
		assertEquals(DicomUtil.SECONDARY_CAPTURE_SOP_CLASS_UID, e.get("00020002"));
		assertEquals(e.get("00020003"), e.get("00080018"), "meta and dataset SOP Instance UID must match");
		assertEquals("123456789012", e.get("00100020"));
		assertEquals("SHARMA^RAVI^", e.get("00100010"));
		assertEquals("19900517", e.get("00100030"));
		assertEquals("M", e.get("00100040"));
		assertEquals("CHEST", e.get("00180015"));
		assertEquals("PA", e.get("00185101"));
		assertEquals("Chest PA", e.get("0008103E"));
		assertEquals("XRAY", e.get("00081030"));
		assertEquals("Cough for 3 weeks", e.get("00204000"));
		assertEquals("20261123", e.get("00080020"));
		assertEquals("3", e.get("00200013"));
		assertEquals("RGB", e.get("00280004"));
		assertEquals(3, e.get("00280002"));
		assertEquals(0, e.get("00280006"));
		assertEquals(40, e.get("00280010"));
		assertEquals(60, e.get("00280011"));
		assertEquals(8, e.get("00280100"));
		assertEquals(40 * 60 * 3, e.get("7FE00010.length"));
		assertEquals("OB", e.get("7FE00010.vr"));
		assertEquals("123456789012", DicomUtil.readPatientId(dicom));
	}

	@Test
	void grayPngStaysMonochromeWithExactPixels() throws IOException {
		BufferedImage img = new BufferedImage(4, 2, BufferedImage.TYPE_BYTE_GRAY);
		int[] values = { 0, 50, 100, 150, 200, 250, 255, 7 };
		for (int i = 0; i < values.length; i++) {
			img.getRaster().setSample(i % 4, i / 4, 0, values[i]);
		}
		byte[] dicom = DicomUtil.toSecondaryCapture(encode(img, "png"), study(), 1);
		Map<String, Object> e = parse(dicom);

		assertEquals("MONOCHROME2", e.get("00280004"));
		assertEquals(1, e.get("00280002"));
		assertTrue(!e.containsKey("00280006"), "Planar Configuration only for colour");
		assertEquals(8, e.get("00280101"));
		byte[] expected = new byte[values.length];
		for (int i = 0; i < values.length; i++) {
			expected[i] = (byte) values[i];
		}
		assertArrayEquals(expected, (byte[]) e.get("7FE00010"));
	}

	@Test
	void sixteenBitGrayPngKeepsFullDepth() throws IOException {
		BufferedImage img = new BufferedImage(2, 1, BufferedImage.TYPE_USHORT_GRAY);
		img.getRaster().setSample(0, 0, 0, 0x1234);
		img.getRaster().setSample(1, 0, 0, 0xFFFF);
		Map<String, Object> e = parse(DicomUtil.toSecondaryCapture(encode(img, "png"), study(), 1));

		assertEquals(16, e.get("00280100"));
		assertEquals(16, e.get("00280101"));
		assertEquals(15, e.get("00280102"));
		assertEquals("OW", e.get("7FE00010.vr"));
		assertArrayEquals(new byte[] { 0x34, 0x12, (byte) 0xFF, (byte) 0xFF }, (byte[]) e.get("7FE00010"));
	}

	@Test
	void headerValuesAreSanitised() throws IOException {
		DicomUtil.StudyInfo s = new DicomUtil.StudyInfo("BEN\\1", "A^B", null, "", "chest/abdomen-lat", "AP (erect)",
				"desc", null, DicomUtil.newUid(), DicomUtil.newUid(), null);
		Map<String, Object> e = parse(DicomUtil.toSecondaryCapture(image("png", BufferedImage.TYPE_BYTE_GRAY), s, 1));
		assertEquals("BEN/1", e.get("00100020"), "backslash is the DICOM value separator");
		assertEquals("CHEST_ABDOMEN_LA", e.get("00180015"), "CS is upper-case, restricted chars, max 16");
		assertEquals("AP _ERECT_", e.get("00185101"));
		assertEquals("", e.get("00100030"));
		assertTrue(!e.containsKey("00204000"), "no Image Comments when there are no notes");
	}

	@Test
	void rejectsUndecodableImage() {
		byte[] fakeJpeg = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00, 0x01, 0x02 };
		assertThrows(IOException.class, () -> DicomUtil.toSecondaryCapture(fakeJpeg, study(), 1));
	}

	@Test
	void rejectsDecompressionBombBeforeDecoding() throws IOException {
		byte[] png = image("png", BufferedImage.TYPE_BYTE_GRAY);
		// Rewrite the IHDR to declare 20000 x 20000 (400 MP) and fix its CRC.
		writeInt(png, 16, 20000);
		writeInt(png, 20, 20000);
		CRC32 crc = new CRC32();
		crc.update(png, 12, 17);
		writeInt(png, 29, (int) crc.getValue());
		IOException e = assertThrows(IOException.class, () -> DicomUtil.toSecondaryCapture(png, study(), 1));
		assertTrue(e.getMessage().contains("not supported"), e.getMessage());
	}

	// ------------------------------------------------------------------ Patient ID reader

	@Test
	void readsPatientIdFromImplicitVrFileWithUndefinedLengthSequenceBeforeIt() {
		ByteArrayOutputStream ds = new ByteArrayOutputStream();
		implicit(ds, 0x0008, 0x0060, "OT".getBytes(StandardCharsets.US_ASCII));
		// (0008,1110) undefined-length SQ with one undefined-length item holding a nested element
		writeTag(ds, 0x0008, 0x1110);
		le32(ds, 0xFFFFFFFF);
		writeTag(ds, 0xFFFE, 0xE000);
		le32(ds, 0xFFFFFFFF);
		implicit(ds, 0x0008, 0x1150, "1.2.3".getBytes(StandardCharsets.US_ASCII));
		writeTag(ds, 0xFFFE, 0xE00D);
		le32(ds, 0);
		writeTag(ds, 0xFFFE, 0xE0DD);
		le32(ds, 0);
		implicit(ds, 0x0010, 0x0010, "DOE^JOHN".getBytes(StandardCharsets.US_ASCII));
		implicit(ds, 0x0010, 0x0020, "BEN0042 ".getBytes(StandardCharsets.US_ASCII));

		byte[] file = part10(DicomUtil.IMPLICIT_VR_LITTLE_ENDIAN, ds.toByteArray());
		assertEquals("BEN0042", DicomUtil.readPatientId(file));
	}

	@Test
	void patientIdIsNullWhenAbsentTruncatedOrNotDicom() {
		ByteArrayOutputStream ds = new ByteArrayOutputStream();
		implicit(ds, 0x0008, 0x0060, "OT".getBytes(StandardCharsets.US_ASCII));
		implicit(ds, 0x0020, 0x0011, "1 ".getBytes(StandardCharsets.US_ASCII));
		assertNull(DicomUtil.readPatientId(part10(DicomUtil.IMPLICIT_VR_LITTLE_ENDIAN, ds.toByteArray())));

		ByteArrayOutputStream truncated = new ByteArrayOutputStream();
		writeTag(truncated, 0x0010, 0x0020);
		le32(truncated, 500); // claims 500 bytes, has none
		assertNull(DicomUtil.readPatientId(part10(DicomUtil.IMPLICIT_VR_LITTLE_ENDIAN, truncated.toByteArray())));

		assertNull(DicomUtil.readPatientId("not dicom".getBytes(StandardCharsets.US_ASCII)));
		assertNull(DicomUtil.readPatientId(part10("1.2.840.10008.1.2.2", new byte[0])), "big endian unsupported");
	}

	// ------------------------------------------------------------------ helpers

	static byte[] image(String format, int type) throws IOException {
		BufferedImage img = new BufferedImage(60, 40, type);
		Graphics2D g = img.createGraphics();
		g.setColor(Color.DARK_GRAY);
		g.fillRect(0, 0, 60, 40);
		g.setColor(Color.WHITE);
		g.fillOval(10, 5, 30, 30);
		g.dispose();
		return encode(img, format);
	}

	static byte[] encode(BufferedImage img, String format) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		assertTrue(ImageIO.write(img, format, out), "no ImageIO writer for " + format);
		return out.toByteArray();
	}

	private static void writeInt(byte[] b, int pos, int v) {
		b[pos] = (byte) (v >>> 24);
		b[pos + 1] = (byte) (v >>> 16);
		b[pos + 2] = (byte) (v >>> 8);
		b[pos + 3] = (byte) v;
	}

	/** Part-10 file with an Explicit VR LE meta group declaring the given transfer syntax. */
	static byte[] part10(String transferSyntax, byte[] dataset) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(new byte[128]);
		out.writeBytes("DICM".getBytes(StandardCharsets.US_ASCII));
		byte[] ts = transferSyntax.getBytes(StandardCharsets.US_ASCII);
		if (ts.length % 2 != 0) {
			ts = java.util.Arrays.copyOf(ts, ts.length + 1);
		}
		writeTag(out, 0x0002, 0x0010);
		out.write('U');
		out.write('I');
		le16(out, ts.length);
		out.writeBytes(ts);
		out.writeBytes(dataset);
		return out.toByteArray();
	}

	private static void implicit(ByteArrayOutputStream out, int group, int element, byte[] value) {
		writeTag(out, group, element);
		le32(out, value.length);
		out.writeBytes(value);
	}

	private static void writeTag(ByteArrayOutputStream out, int group, int element) {
		le16(out, group);
		le16(out, element);
	}

	private static void le16(ByteArrayOutputStream out, int v) {
		out.write(v & 0xFF);
		out.write((v >> 8) & 0xFF);
	}

	private static void le32(ByteArrayOutputStream out, int v) {
		le16(out, v & 0xFFFF);
		le16(out, (v >>> 16) & 0xFFFF);
	}

	/***
	 * Strict walker for the Explicit VR LE files we write: checks preamble, group length,
	 * ascending tag order, even lengths and that the file is consumed exactly. Returns tag ->
	 * value (strings trimmed, US as Integer, pixel data as byte[] plus ".vr"/".length").
	 */
	static Map<String, Object> parse(byte[] f) {
		assertEquals('D', f[128]);
		assertEquals('M', f[131]);
		Map<String, Object> out = new LinkedHashMap<>();
		int pos = 132;
		long previousTag = -1;
		Integer metaEnd = null;
		while (pos < f.length) {
			int group = u16(f, pos);
			int element = u16(f, pos + 2);
			if (metaEnd != null && group != 0x0002) {
				// The first dataset element must start exactly where the declared meta group length ends.
				assertEquals((int) metaEnd, pos, "file meta group length (0002,0000) does not match the meta group");
				previousTag = -1; // dataset starts a new ascending run after the meta group
				metaEnd = null;
			}
			long tag = ((long) group << 16) | element;
			assertTrue(tag > previousTag, String.format("tags out of order at %08X", tag));
			previousTag = tag;
			String vr = new String(f, pos + 4, 2, StandardCharsets.US_ASCII);
			int length;
			int header;
			if (DicomUtil.isLongVr(vr)) {
				assertEquals(0, u16(f, pos + 6), "reserved bytes");
				length = (int) (u16(f, pos + 8) | ((long) u16(f, pos + 10) << 16));
				header = 12;
			} else {
				length = u16(f, pos + 6);
				header = 8;
			}
			assertEquals(0, length % 2, String.format("odd length for %08X", tag));
			assertTrue(pos + header + length <= f.length, "element runs past end");
			String key = String.format("%08X", tag);
			byte[] value = java.util.Arrays.copyOfRange(f, pos + header, pos + header + length);
			if (tag == 0x00020000L) {
				metaEnd = pos + header + length + (int) (u16(value, 0) | ((long) u16(value, 2) << 16));
			}
			if ("US".equals(vr)) {
				out.put(key, u16(value, 0));
			} else if ("OB".equals(vr) || "OW".equals(vr)) {
				out.put(key, value);
				out.put(key + ".vr", vr);
				out.put(key + ".length", length);
			} else {
				out.put(key, new String(value, StandardCharsets.UTF_8).replace("\0", "").trim());
			}
			pos += header + length;
		}
		assertEquals(f.length, pos, "file must be consumed exactly");
		return out;
	}

	private static int u16(byte[] d, int p) {
		return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8);
	}
}
