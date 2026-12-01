package com.iemr.mmu.service.dataSyncLayerCentral;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class DataSyncRepositoryCentralEmptyLabelTest {

	private DataSyncRepositoryCentral repo;
	private JdbcTemplate jdbc;

	@BeforeEach
	void setUp() {
		repo = new DataSyncRepositoryCentral();
		jdbc = mock(JdbcTemplate.class);
		ReflectionTestUtils.setField(repo, "jdbcTemplate", jdbc);
	}

	private void candidates(Long... ids) {
		when(jdbc.queryForList(anyString(), eq(Long.class), any(Object[].class))).thenReturn(List.of(ids));
	}

	@Test
	void oneEmptyLabelVisitGetsTheVanId() {
		candidates(11542L);
		when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

		DataSyncRepositoryCentral.EmptyLabelClaim claim = repo.claimEmptyLabelRow("db_iemr", "t_benvisitdetail",
				"BenVisitID", 1838, "462", 10046200001838L, 336397L, null);

		assertEquals(11542L, claim.centralId());
		assertNull(claim.reason());
		ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<Object[]> params = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).update(sql.capture(), params.capture());
		assertEquals("UPDATE db_iemr.t_benvisitdetail SET VanSerialNo = ? WHERE BenVisitID = ? AND VanSerialNo IS NULL",
				sql.getValue());
		assertEquals(List.of("1838", 11542L), List.of(params.getValue()));
	}

	@Test
	void prescriptionAlsoGetsItsCentralVisit() {
		candidates(3550L);
		when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

		DataSyncRepositoryCentral.EmptyLabelClaim claim = repo.claimEmptyLabelRow("db_iemr", "t_prescription",
				"PrescriptionID", 139, "462", 10046200001838L, 336397L, 11572L);

		assertEquals(3550L, claim.centralId());
		ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<Object[]> params = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).update(sql.capture(), params.capture());
		assertEquals("UPDATE db_iemr.t_prescription SET VanSerialNo = ?, BenVisitID = ?"
				+ " WHERE PrescriptionID = ? AND VanSerialNo IS NULL", sql.getValue());
		assertEquals(List.of("139", 11572L, 3550L), List.of(params.getValue()));
	}

	@Test
	void lookupIsByVanVisitCodeAndBeneficiaryOnEmptyLabelsOnly() {
		candidates();

		DataSyncRepositoryCentral.EmptyLabelClaim claim = repo.claimEmptyLabelRow("db_iemr", "t_prescription",
				"PrescriptionID", 556, "525", 10052500002935L, 920797L, null);

		assertNull(claim.centralId());
		assertNull(claim.reason());
		ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<Object[]> params = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).queryForList(sql.capture(), eq(Long.class), params.capture());
		assertTrue(sql.getValue().contains("WHERE VanID = ? AND VisitCode = ? AND BeneficiaryRegID = ?"
				+ " AND VanSerialNo IS NULL"));
		assertEquals(List.of("525", "10052500002935", "920797"), List.of(params.getValue()));
		verify(jdbc, never()).update(anyString(), any(Object[].class));
	}

	@Test
	void severalEmptyLabelRowsAreNotGuessed() {
		candidates(14422L, 14423L);

		DataSyncRepositoryCentral.EmptyLabelClaim claim = repo.claimEmptyLabelRow("db_iemr", "t_prescription",
				"PrescriptionID", 609, "436", 10043600000910L, 185947L, null);

		assertNull(claim.centralId());
		assertNotNull(claim.reason());
		verify(jdbc, never()).update(anyString(), any(Object[].class));
	}

	@Test
	void rowFilledMeanwhileIsReported() {
		candidates(11542L);
		when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);

		DataSyncRepositoryCentral.EmptyLabelClaim claim = repo.claimEmptyLabelRow("db_iemr", "t_benvisitdetail",
				"BenVisitID", 1838, "462", 10046200001838L, 336397L, null);

		assertNull(claim.centralId());
		assertNotNull(claim.reason());
	}

	@Test
	void withoutVisitCodeOrBeneficiaryNothingIsLookedUp() {
		DataSyncRepositoryCentral.EmptyLabelClaim claim = repo.claimEmptyLabelRow("db_iemr", "t_prescription",
				"PrescriptionID", 556, "525", null, 920797L, null);

		assertNull(claim.centralId());
		assertNull(claim.reason());
		verify(jdbc, never()).queryForList(anyString(), eq(Long.class), any(Object[].class));
	}
}
