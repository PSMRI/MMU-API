package com.iemr.mmu.service.stoptb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import com.iemr.mmu.repo.stoptb.ClinicalAssessmentRepository;
import com.iemr.mmu.repo.stoptb.ClinicalAssessmentRepository.ClinicalAssessmentBeneficiary;
import com.iemr.mmu.repo.stoptb.ClinicalAssessmentRepository.SearchCriteria;

class ClinicalAssessmentServiceTest {

	@Mock
	private ClinicalAssessmentRepository repository;

	@InjectMocks
	private ClinicalAssessmentService service;

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);
	}

	@Test
	void parse_villageOnly_usesDefaults() {
		SearchCriteria c = service.parseCriteria("{\"villageID\": 101}");
		assertEquals(101, c.villageID());
		assertNull(c.beneficiaryID());
		assertNull(c.beneficiaryRegID());
		assertNull(c.beneficiaryName());
		assertEquals(1, c.pageNo());
		assertEquals(ClinicalAssessmentService.DEFAULT_PAGE_SIZE, c.pageSize());
	}

	@Test
	void parse_withoutVillage_listsAllVillages() {
		SearchCriteria c = service.parseCriteria("{}");
		assertNull(c.villageID());
		assertEquals(1, c.pageNo());
		assertEquals(ClinicalAssessmentService.DEFAULT_PAGE_SIZE, c.pageSize());
		assertNull(service.parseCriteria("{\"villageID\": null, \"pageNo\": 2}").villageID());
		assertNull(service.parseCriteria("{\"villageID\": \"\"}").villageID());
	}

	@Test
	void parse_allFilters_acceptsNumbersAsStrings() {
		SearchCriteria c = service.parseCriteria("{\"villageID\": \"101\", \"beneficiaryID\": \"123456789012\", "
				+ "\"beneficiaryRegID\": 55, \"beneficiaryName\": \"  Ram \", \"pageNo\": 2, \"pageSize\": 10}");
		assertEquals(101, c.villageID());
		assertEquals(123456789012L, c.beneficiaryID());
		assertEquals(55L, c.beneficiaryRegID());
		assertEquals("Ram", c.beneficiaryName());
		assertEquals(2, c.pageNo());
		assertEquals(10, c.pageSize());
	}

	@Test
	void parse_blankOptionalFilters_areIgnored() {
		SearchCriteria c = service.parseCriteria(
				"{\"villageID\": 1, \"beneficiaryID\": \"\", \"beneficiaryRegID\": null, \"beneficiaryName\": \"  \"}");
		assertNull(c.beneficiaryID());
		assertNull(c.beneficiaryRegID());
		assertNull(c.beneficiaryName());
	}

	@Test
	void parse_pageSizeIsCapped() {
		SearchCriteria c = service.parseCriteria("{\"villageID\": 1, \"pageSize\": 100000}");
		assertEquals(ClinicalAssessmentService.MAX_PAGE_SIZE, c.pageSize());
	}

	@Test
	void parse_rejectsNegativePagingThatWouldWrapToPositiveInt() {
		// (int) -4294967295L == 1: must be rejected on the long, not accepted as page 1 / size 1
		assertThrows(IllegalArgumentException.class,
				() -> service.parseCriteria("{\"villageID\": 1, \"pageNo\": -4294967295}"));
		assertThrows(IllegalArgumentException.class,
				() -> service.parseCriteria("{\"villageID\": 1, \"pageSize\": -4294967295}"));
		assertThrows(IllegalArgumentException.class, () -> service.parseCriteria("{\"villageID\": 1, \"pageNo\": 0}"));
	}

	@Test
	void parse_rejectsInvalidInput() {
		assertThrows(IllegalArgumentException.class, () -> service.parseCriteria(null));
		assertThrows(IllegalArgumentException.class, () -> service.parseCriteria("not json"));
		// villageID is optional, but when sent it must be a valid positive number
		assertThrows(IllegalArgumentException.class, () -> service.parseCriteria("{\"villageID\": 0}"));
		assertThrows(IllegalArgumentException.class, () -> service.parseCriteria("{\"villageID\": -5}"));
		assertThrows(IllegalArgumentException.class, () -> service.parseCriteria("{\"villageID\": \"abc\"}"));
		assertThrows(IllegalArgumentException.class,
				() -> service.parseCriteria("{\"villageID\": 1, \"beneficiaryID\": \"12x\"}"));
		assertThrows(IllegalArgumentException.class, () -> service.parseCriteria("{\"villageID\": 1, \"pageNo\": 0}"));
		assertThrows(IllegalArgumentException.class,
				() -> service.parseCriteria("{\"villageID\": 1, \"beneficiaryName\": \"" + "a".repeat(101) + "\"}"));
	}

	@Test
	void getLineList_returnsPageWithCategories() {
		ClinicalAssessmentBeneficiary row = new ClinicalAssessmentBeneficiary(10L, 999L, "Ram Kumar", 8, "Male",
				"2018-01-01", null, 101, "Village A", "2026-11-01T10:00", List.of(
						ClinicalAssessmentRepository.CATEGORY_CHILD_3_TO_14),
				false, false, null, null, null, null, null, null, null, "999-1-XRAY_CHEST", "XRAY_CHEST");
		when(repository.count(any())).thenReturn(1L);
		when(repository.find(any())).thenReturn(List.of(row));

		String json = service.getLineList("{\"villageID\": 101, \"beneficiaryName\": \"ram\"}");

		ArgumentCaptor<SearchCriteria> captor = ArgumentCaptor.forClass(SearchCriteria.class);
		verify(repository).find(captor.capture());
		assertEquals("ram", captor.getValue().beneficiaryName());
		assertTrue(json.contains("\"totalCount\":1"));
		assertTrue(json.contains("\"beneficiaryRegID\":10"));
		assertTrue(json.contains("CHILD_3_TO_14_YEARS"));
		// nulls are kept so the UI always gets the same keys
		assertTrue(json.contains("\"cxrResult\":null"));
	}

	@Test
	void getLineList_skipsPageQueryWhenNothingMatches() {
		when(repository.count(any())).thenReturn(0L);
		String json = service.getLineList("{\"villageID\": 101}");
		verify(repository, never()).find(any());
		assertTrue(json.contains("\"beneficiaries\":[]"));
	}
}
