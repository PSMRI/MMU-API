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
package com.iemr.mmu.service.dataSyncActivity;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Ends the logins of users whose ID changes (STOP-966): their tokens carry the old ID, which may belong to another
 * user afterwards. The keys are the ones Common-API writes at login, in the Redis shared by the services of the
 * laptop.
 */
@Component
class RemappedUserSessions {

	private final Logger logger = LoggerFactory.getLogger(this.getClass().getSimpleName());

	private static final long FALLBACK_DENY_MS = TimeUnit.DAYS.toMillis(1);

	@Autowired
	private RedisConnectionFactory connectionFactory;

	/** Never throws: with Redis down nobody is logged in, and the user IDs must not depend on it. */
	void end(Collection<String> userNames, Collection<Integer> userIds) {
		try {
			StringRedisTemplate redis = new StringRedisTemplate(connectionFactory);
			for (String userName : userNames)
				if (userName != null)
					endLogin(redis, userName.trim().toLowerCase(Locale.ROOT));
			deleteRefreshTokens(redis, userIds);
			for (Integer id : userIds)
				// the roles have no expiry: the next owner of the ID would keep the roles of this user
				redis.delete(List.of("user_" + id, "roles:" + id));
		} catch (Exception e) {
			logger.warn("Logins of users with a changed ID were not ended: {}", e.getMessage());
		}
	}

	private void endLogin(StringRedisTemplate redis, String userName) {
		String accessToken = redis.opsForValue().get("jti:" + userName); // <jti>|<userID>
		if (accessToken != null) {
			Long ttl = redis.getExpire("jti:" + userName, TimeUnit.MILLISECONDS);
			redis.opsForValue().set("denied_" + accessToken.split("\\|", 2)[0], " ",
					ttl == null || ttl <= 0 ? FALLBACK_DENY_MS : ttl, TimeUnit.MILLISECONDS);
			redis.delete("jti:" + userName);
		}
		String session = redis.opsForValue().get(userName);
		if (session != null) {
			redis.delete(session);
			redis.delete(userName);
		}
	}

	private void deleteRefreshTokens(StringRedisTemplate redis, Collection<Integer> userIds) {
		Set<String> ids = new HashSet<>();
		for (Integer id : userIds)
			ids.add(String.valueOf(id));
		Set<String> tokens = new HashSet<>();
		try (Cursor<String> keys = redis.scan(ScanOptions.scanOptions().match("refresh:*").count(500).build())) {
			while (keys.hasNext()) {
				String key = keys.next();
				String owner = redis.opsForValue().get(key);
				// stored as JSON text, so it may be quoted
				if (owner != null && ids.contains(owner.replace("\"", "")))
					tokens.add(key);
			}
		}
		if (!tokens.isEmpty())
			redis.delete(tokens);
	}
}
