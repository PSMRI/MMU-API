package com.iemr.mmu.service.dataSyncLayerCentral;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class GetDataFromVanAndSyncToDBVanLinksTest {

	private GetDataFromVanAndSyncToDBImpl service;
	private DataSyncRepositoryCentral repo;

	@BeforeEach
	void setUp() {
		service = new GetDataFromVanAndSyncToDBImpl();
		repo = mock(DataSyncRepositoryCentral.class);
		ReflectionTestUtils.setField(service, "dataSyncRepositoryCentral", repo);
	}

	private static Map<String, Object> row(Object... kv) {
		Map<String, Object> m = new HashMap<>();
		for (int i = 0; i < kv.length; i += 2)
			m.put((String) kv[i], kv[i + 1]);
		return m;
	}

	@Test
	void prescriptionGetsTheCentralIdOfItsVisit() {
		// laptop visit 1261 of van 428 is central visit 5003 (central's own 1261 is another van's visit)
		when(repo.findCentralIdOfVanRow("db_iemr", "t_benvisitdetail", "BenVisitID", 1261, "428")).thenReturn(5003L);
		Map<String, Object> rx = row("PrescriptionID", 378, "BenVisitID", 1261, "VanID", 428);

		String error = service.translateVanLinks("db_iemr", "t_prescription", rx,
				List.of("BenVisitID", "VanSerialNo", "VanID"), "428");

		assertNull(error);
		assertEquals(5003L, rx.get("BenVisitID"));
		assertEquals(378, rx.get("PrescriptionID")); // own ID of t_prescription is not a link
	}

	@Test
	void prescribedDrugGetsCentralVisitAndPrescription() {
		when(repo.findCentralIdOfVanRow("db_iemr", "t_benvisitdetail", "BenVisitID", 1261, "428")).thenReturn(5003L);
		when(repo.findCentralIdOfVanRow("db_iemr", "t_prescription", "PrescriptionID", 378, "428")).thenReturn(9001L);
		Map<String, Object> drug = row("PrescribedDrugID", 5, "BenVisitID", 1261, "PrescriptionID", 378);

		assertNull(service.translateVanLinks("db_iemr", "t_prescribeddrug", drug,
				Arrays.asList("BenVisitID", "PrescriptionID", "VanSerialNo"), "428"));

		assertEquals(5003L, drug.get("BenVisitID"));
		assertEquals(9001L, drug.get("PrescriptionID"));
	}

	@Test
	void parentNotOnCentralYetIsNotSaved() {
		when(repo.findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString())).thenReturn(null);
		Map<String, Object> rx = row("BenVisitID", 1991);

		String error = service.translateVanLinks("db_iemr", "t_prescription", rx, List.of("BenVisitID"), "428");

		assertNotNull(error);
		assertEquals(1991, rx.get("BenVisitID")); // left as it was, row not saved
	}

	@Test
	void visitItselfAndRowsWithoutLinksAreUnchanged() {
		Map<String, Object> visit = row("BenVisitID", 1261, "VisitCode", 10042800001261L);
		assertNull(service.translateVanLinks("db_iemr", "t_benvisitdetail", visit, List.of("BenVisitID"), "428"));
		assertEquals(1261, visit.get("BenVisitID"));

		Map<String, Object> batch = row("ItemStockEntryID", 41, "FacilityID", 428);
		assertNull(service.translateVanLinks("db_iemr", "t_itemstockentry", batch, List.of("FacilityID"), "428"));

		Map<String, Object> noVan = row("BenVisitID", 1261);
		assertNull(service.translateVanLinks("db_iemr", "t_prescription", noVan, List.of("BenVisitID"), null));
		verify(repo, never()).findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString());
	}

	@Test
	void linkColumnNotUploadedIsLeftAlone() {
		Map<String, Object> issue = row("PrescriptionID", 378);

		assertNull(service.translateVanLinks("db_iemr", "t_patientissue", issue, List.of("VisitCode"), "428"));

		verify(repo, never()).findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString());
	}

	@Test
	void drugOfAnOldPrescriptionWithoutVanSerialNoLinksToIt() {
		// Subir Van2: prescription 556 was uploaded by central 3.9.2 without VanSerialNo
		when(repo.findCentralIdOfVanRow("db_iemr", "t_benvisitdetail", "BenVisitID", 2935, "525")).thenReturn(4100L);
		when(repo.findCentralIdOfVanRow("db_iemr", "t_prescription", "PrescriptionID", 556, "525")).thenReturn(null);
		when(repo.claimEmptyLabelRow("db_iemr", "t_prescription", "PrescriptionID", 556, "525", 10052500002935L,
				920797L, 4100L)).thenReturn(new DataSyncRepositoryCentral.EmptyLabelClaim(28262L, null));
		Map<String, Object> drug = row("BenVisitID", 2935, "PrescriptionID", 556, "VisitCode", 10052500002935L,
				"BeneficiaryRegID", 920797L);

		assertNull(service.translateVanLinks("db_iemr", "t_prescribeddrug", drug,
				Arrays.asList("BenVisitID", "PrescriptionID", "VanSerialNo"), "525"));

		assertEquals(4100L, drug.get("BenVisitID"));
		assertEquals(28262L, drug.get("PrescriptionID"));
	}

	@Test
	void severalOldCopiesAreReportedNotGuessed() {
		when(repo.findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString())).thenReturn(null);
		when(repo.claimEmptyLabelRow(anyString(), anyString(), anyString(), any(), anyString(), any(), any(), any()))
				.thenReturn(new DataSyncRepositoryCentral.EmptyLabelClaim(null, "2 t_benvisitdetail rows"));
		Map<String, Object> rx = row("BenVisitID", 910, "VisitCode", 10043600000910L, "BeneficiaryRegID", 185947L);

		String error = service.translateVanLinks("db_iemr", "t_prescription", rx, List.of("BenVisitID"), "436");

		assertNotNull(error);
		assertTrue(error.contains("2 t_benvisitdetail rows"));
		assertEquals(910, rx.get("BenVisitID"));
	}

	@Test
	void claimCanBeSwitchedOff() {
		ReflectionTestUtils.setField(service, "claimEmptyLabelsEnabled", false);
		when(repo.findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString())).thenReturn(null);
		Map<String, Object> rx = row("BenVisitID", 910, "VisitCode", 10043600000910L, "BeneficiaryRegID", 185947L);

		assertNotNull(service.translateVanLinks("db_iemr", "t_prescription", rx, List.of("BenVisitID"), "436"));
		verify(repo, never()).claimEmptyLabelRow(anyString(), anyString(), anyString(), any(), anyString(), any(),
				any(), any());
	}

	@Test
	void stopTbExamLinksItsVisitByBenVisitIdSmallB() {
		// Akkalkuva Van2: laptop visit 2293 is central visit 74138 (central 2293 is another van's patient)
		when(repo.findCentralIdOfVanRow("db_iemr", "t_benvisitdetail", "BenVisitID", 2293, "531")).thenReturn(74138L);
		Map<String, Object> exam = row("id", 41, "benVisitID", 2293, "visitCode", 10053100002293L, "vanID", 531);

		assertNull(service.translateVanLinks("db_iemr", "tb_stoptb_general_examination", exam,
				List.of("benVisitID", "visitCode", "vanSerialNo", "vanID"), "531"));

		assertEquals(74138L, exam.get("benVisitID"));
	}

	@Test
	void stopTbOpdWithoutVisitIsNotRejected() {
		Map<String, Object> opd = row("id", 7, "benVisitID", 0, "visitCode", 10053100002293L);

		assertNull(service.translateVanLinks("db_iemr", "tb_stoptb_general_opd", opd,
				List.of("benVisitID", "visitCode", "vanSerialNo"), "531"));

		assertEquals(0, opd.get("benVisitID"));
		verify(repo, never()).findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString());
	}

	@Test
	void stopTbVisitNotOnCentralYetIsSentAgain() {
		when(repo.findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString())).thenReturn(null);
		Map<String, Object> exam = row("benVisitID", 5001);

		assertNotNull(service.translateVanLinks("db_iemr", "tb_stoptb_general_examination", exam,
				List.of("benVisitID"), "531"));
		assertEquals(5001, exam.get("benVisitID"));
	}
	@Test
	void stopTbExamOfAnOldVisitWithoutVanSerialNoLinksToIt() {
		// visit uploaded by central 3.9.2 without VanSerialNo: found by van + visitCode + patient
		when(repo.findCentralIdOfVanRow(anyString(), anyString(), anyString(), any(), anyString())).thenReturn(null);
		when(repo.claimEmptyLabelRow("db_iemr", "t_benvisitdetail", "BenVisitID", 2935, "525", 10052500002935L,
				920797L, null)).thenReturn(new DataSyncRepositoryCentral.EmptyLabelClaim(4100L, null));
		Map<String, Object> exam = row("benVisitID", 2935, "visitCode", 10052500002935L, "beneficiary_reg_id", 920797L);

		assertNull(service.translateVanLinks("db_iemr", "tb_stoptb_general_examination", exam,
				List.of("benVisitID", "visitCode", "beneficiary_reg_id"), "525"));

		assertEquals(4100L, exam.get("benVisitID"));
	}
}
