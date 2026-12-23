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

/** One part of a sync run. All steps of a run are planned first, so every section has its total from the start. */
public interface SyncStep {

	/** Step name, one of the SyncRun.STEP_ constants. */
	String name();

	/** Adds this step's items to the run, with how much each has to do. Must not call the central server. */
	void plan(SyncContext ctx) throws Exception;

	void run(SyncContext ctx) throws SyncInterruptedException, SyncCancelledException, Exception;
}
