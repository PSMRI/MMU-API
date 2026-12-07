package com.iemr.mmu.controller.stoptb;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.iemr.mmu.service.stoptb.ClinicalAssessmentService;

class ClinicalAssessmentControllerTest {
	private static final String URL = "/stopTb/clinicalAssessment/getBeneficiaries";

	private MockMvc mockMvc;

	@Mock
	private ClinicalAssessmentService service;

	@InjectMocks
	private ClinicalAssessmentController controller;

	@BeforeEach
	void setUp() {
		MockitoAnnotations.openMocks(this);
		mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
	}

	@Test
	void getBeneficiaries_success() throws Exception {
		when(service.getLineList(anyString())).thenReturn("{\"totalCount\":0,\"beneficiaries\":[]}");
		mockMvc.perform(MockMvcRequestBuilders.post(URL).header("Authorization", "Bearer token")
				.contentType("application/json").content("{\"villageID\": 1}"))
				.andExpect(MockMvcResultMatchers.status().isOk())
				.andExpect(MockMvcResultMatchers.content().string(containsString("\"statusCode\":200")))
				.andExpect(MockMvcResultMatchers.content().string(containsString("totalCount")));
	}

	@Test
	void getBeneficiaries_invalidRequest() throws Exception {
		when(service.getLineList(anyString())).thenThrow(new IllegalArgumentException("villageID is required"));
		mockMvc.perform(MockMvcRequestBuilders.post(URL).header("Authorization", "Bearer token")
				.contentType("application/json").content("{}"))
				.andExpect(MockMvcResultMatchers.status().isOk())
				.andExpect(MockMvcResultMatchers.content().string(containsString("villageID is required")))
				.andExpect(MockMvcResultMatchers.content().string(containsString("5001")));
	}

	@Test
	void getBeneficiaries_unexpectedError() throws Exception {
		when(service.getLineList(anyString())).thenThrow(new RuntimeException("db down"));
		mockMvc.perform(MockMvcRequestBuilders.post(URL).header("Authorization", "Bearer token")
				.contentType("application/json").content("{\"villageID\": 1}"))
				.andExpect(MockMvcResultMatchers.status().isOk())
				.andExpect(MockMvcResultMatchers.content().string(containsString("Error while fetching")))
				.andExpect(MockMvcResultMatchers.content().string(containsString("5000")));
	}
}
