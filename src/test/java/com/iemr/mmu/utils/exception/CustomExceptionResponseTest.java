/*
* AMRIT – Accessible Medical Records via Integrated Technologies 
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
package com.iemr.mmu.utils.exception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.sql.SQLException;
import java.text.ParseException;

import org.json.JSONException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CustomExceptionResponseTest {

	@Test
	@DisplayName("a JSON object response is passed through as data")
	void setResponse_keepsAJsonObjectAsData() {
		CustomExceptionResponse response = new CustomExceptionResponse();
		response.setResponse("{\"name\":\"Asha\"}");

		assertTrue(response.isSuccess());
		assertEquals(CustomExceptionResponse.SUCCESS, response.getStatusCode());
		assertEquals("{\"name\":\"Asha\"}", response.getData());
	}

	@Test
	@DisplayName("a JSON array response is passed through as data")
	void setResponse_keepsAJsonArrayAsData() {
		CustomExceptionResponse response = new CustomExceptionResponse();
		response.setResponse("[{\"name\":\"Asha\"}]");

		assertTrue(response.getData().startsWith("["));
	}

	@Test
	@DisplayName("a plain message response is wrapped in a response object")
	void setResponse_wrapsAPlainMessage() {
		CustomExceptionResponse response = new CustomExceptionResponse();
		response.setResponse("Data saved successfully");

		assertTrue(response.getData().contains("Data saved successfully"));
	}

	@Test
	@DisplayName("each database failure maps to the database status code")
	void setError_mapsEveryDatabaseFailureToTheDatabaseCode() {
		assertEquals(CustomExceptionResponse.DB_EXCEPTION, errorFor(new SQLException("bad sql")));
		assertEquals(CustomExceptionResponse.DB_EXCEPTION,
				errorFor(new org.hibernate.exception.SQLGrammarException("bad grammar", new SQLException())));
		assertEquals(CustomExceptionResponse.DB_EXCEPTION,
				errorFor(new org.hibernate.exception.DataException("bad data", new SQLException())));
		assertEquals(CustomExceptionResponse.DB_EXCEPTION,
				errorFor(new org.hibernate.exception.ConstraintViolationException("violated", new SQLException(),
						"constraint")));
		assertEquals(CustomExceptionResponse.DB_EXCEPTION,
				errorFor(new org.hibernate.exception.GenericJDBCException("generic", new SQLException())));
		assertEquals(CustomExceptionResponse.DB_EXCEPTION,
				errorFor(new org.hibernate.exception.JDBCConnectionException("no connection", new SQLException())));
		assertEquals(CustomExceptionResponse.DB_EXCEPTION,
				errorFor(new org.hibernate.exception.LockAcquisitionException("locked", new SQLException())));
		assertEquals(CustomExceptionResponse.DB_EXCEPTION, errorFor(
				new org.springframework.dao.InvalidDataAccessResourceUsageException("bad usage")));
	}

	@Test
	@DisplayName("each remaining failure maps to its own status code")
	void setError_mapsEachRemainingFailureToItsStatusCode() {
		assertEquals(CustomExceptionResponse.USERID_FAILURE, errorFor(new IEMRException("bad user")));
		assertEquals(CustomExceptionResponse.OBJECT_FAILURE, errorFor(new JSONException("bad json")));
		assertEquals(CustomExceptionResponse.ENVIRONMENT_EXCEPTION, errorFor(new ParseException("bad date", 0)));
		assertEquals(CustomExceptionResponse.ENVIRONMENT_EXCEPTION, errorFor(new NullPointerException("npe")));
		assertEquals(CustomExceptionResponse.ENVIRONMENT_EXCEPTION,
				errorFor(new ArrayIndexOutOfBoundsException("index")));
		assertEquals(CustomExceptionResponse.ENVIRONMENT_EXCEPTION, errorFor(new IOException("io")));
		assertEquals(CustomExceptionResponse.ENVIRONMENT_EXCEPTION, errorFor(new ConnectException("refused")));
		assertEquals(CustomExceptionResponse.GENERIC_FAILURE, errorFor(new IllegalStateException("boom")));
	}

	/** The response reads the cause, so every failure is wrapped before it is reported. */
	private int errorFor(Throwable cause) {
		CustomExceptionResponse response = new CustomExceptionResponse();
		response.setError(new Exception("wrapped", cause));
		return response.getStatusCode();
	}

	@Test
	@DisplayName("an explicit error carries its own code, message and status")
	void setError_carriesTheGivenCodeAndMessage() {
		CustomExceptionResponse response = new CustomExceptionResponse();
		response.setError(404, "Not found", "NOT_FOUND");

		assertEquals(404, response.getStatusCode());
		assertEquals("Not found", response.getErrorMessage());
		assertEquals("NOT_FOUND", response.getStatus());
		assertFalse(response.isSuccess());

		response.setError(400, "Bad request");
		assertEquals("Bad request", response.getStatus());
	}

	@Test
	@DisplayName("a failed response carries no data")
	void getData_returnsNothingForAFailedResponse() {
		assertNull(new CustomExceptionResponse().getData());
	}

	@Test
	@DisplayName("serialising with nulls keeps the empty data field")
	void toStringWithSerialization_keepsTheEmptyDataField() {
		assertTrue(new CustomExceptionResponse().toStringWithSerialization().contains("\"data\":null"));
	}
}
