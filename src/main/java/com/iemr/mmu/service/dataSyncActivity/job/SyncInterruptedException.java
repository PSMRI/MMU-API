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
package com.iemr.mmu.service.dataSyncActivity.job;

/**
 * The run cannot go on right now for a reason that is not about the data: no connection, a timeout, the central
 * server not answering properly. Nothing is marked as failed; the rows stay as they were and go with the next run.
 */
public class SyncInterruptedException extends Exception {
	private static final long serialVersionUID = 1L;

	private final boolean loginNeeded;

	public SyncInterruptedException(String message) {
		this(message, false);
	}

	public SyncInterruptedException(String message, boolean loginNeeded) {
		super(message);
		this.loginNeeded = loginNeeded;
	}

	/** True when the central session cannot be renewed and a user has to log in to central again. */
	public boolean isLoginNeeded() {
		return loginNeeded;
	}
}
