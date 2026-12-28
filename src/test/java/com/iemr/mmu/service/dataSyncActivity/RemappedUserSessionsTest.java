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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.iemr.mmu.utils.JwtUtil;
import com.iemr.mmu.utils.TokenDenylist;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/** Two of the tests need a scratch Redis: -Dsync.it.redisPort=6399. */
class RemappedUserSessionsTest {

	private static RemappedUserSessions on(RedisConnectionFactory factory) {
		RemappedUserSessions sessions = new RemappedUserSessions();
		ReflectionTestUtils.setField(sessions, "connectionFactory", factory);
		return sessions;
	}

	@Test
	void redisBeingDownIsReported() {
		RedisConnectionFactory down = mock(RedisConnectionFactory.class);
		when(down.getConnection()).thenThrow(new IllegalStateException("down"));

		assertThrows(RuntimeException.class, () -> on(down).end(List.of("gj-474"), List.of(7)));
	}

	@Test
	void theLoginOfTheUserIsEndedAndNoOther() {
		Integer port = Integer.getInteger("sync.it.redisPort");
		assumeTrue(port != null, "no Redis named with -Dsync.it.redisPort");
		LettuceConnectionFactory factory = new LettuceConnectionFactory("127.0.0.1", port);
		factory.afterPropertiesSet();
		factory.start();
		try {
			StringRedisTemplate redis = new StringRedisTemplate(factory);
			redis.opsForValue().set("jti:gj-474", "token7|7", 1, TimeUnit.HOURS);
			redis.opsForValue().set("jti:other", "token9|9");
			redis.opsForValue().set("refresh:a", "\"7\"");
			redis.opsForValue().set("refresh:b", "\"9\"");
			redis.opsForValue().set("user_7", "{}");
			redis.opsForList().rightPushAll("roles:7", "ROLE_NURSE");
			redis.opsForList().rightPushAll("roles:5421", "ROLE_DOCTOR");
			redis.opsForList().rightPushAll("roles:9", "ROLE_NURSE");
			redis.opsForValue().set("gj-474", "sessionkey");
			redis.opsForValue().set("sessionkey", "{}");

			on(factory).end(List.of("GJ-474 "), List.of(7, 5421));

			assertTrue(redis.hasKey("denied_token7"));
			assertTrue(redis.getExpire("denied_token7") > 3500);
			for (String gone : List.of("jti:gj-474", "refresh:a", "user_7", "roles:7", "roles:5421", "gj-474",
					"sessionkey"))
				assertFalse(redis.hasKey(gone), gone);
			assertEquals("token9|9", redis.opsForValue().get("jti:other"));
			assertTrue(redis.hasKey("refresh:b"));
			assertTrue(redis.hasKey("roles:9"));
		} finally {
			factory.destroy();
		}
	}

	/** The token was issued before the change; ID 7 belongs to somebody else after it. */
	@Test
	void aTokenIssuedBeforeTheChangeIsRefused() {
		Integer port = Integer.getInteger("sync.it.redisPort");
		assumeTrue(port != null, "no Redis named with -Dsync.it.redisPort");
		LettuceConnectionFactory factory = new LettuceConnectionFactory("127.0.0.1", port);
		factory.afterPropertiesSet();
		factory.start();
		try {
			StringRedisTemplate redis = new StringRedisTemplate(factory);
			String secret = "only-for-this-test-".repeat(4);
			TokenDenylist denylist = new TokenDenylist();
			ReflectionTestUtils.setField(denylist, "redisTemplate", redis);
			JwtUtil jwtUtil = new JwtUtil();
			ReflectionTestUtils.setField(jwtUtil, "SECRET_KEY", secret);
			ReflectionTestUtils.setField(jwtUtil, "tokenDenylist", denylist);
			String token = login(redis, secret, "gj-474", 7);
			String otherToken = login(redis, secret, "other", 9);
			assertEquals("7", jwtUtil.getUserIdFromToken(token));

			on(factory).end(List.of("GJ-474"), List.of(7, 5421));

			assertNull(jwtUtil.getUserIdFromToken(token));
			assertEquals("9", jwtUtil.getUserIdFromToken(otherToken));
		} finally {
			factory.destroy();
		}
	}

	/** Token and Redis key as Common-API makes them at a login. */
	private static String login(StringRedisTemplate redis, String secret, String userName, int userId) {
		String jti = UUID.randomUUID().toString();
		redis.opsForValue().set("jti:" + userName, jti + "|" + userId, 1, TimeUnit.HOURS);
		return Jwts.builder().subject(String.valueOf(userId)).claim("userId", String.valueOf(userId)).id(jti)
				.expiration(new Date(System.currentTimeMillis() + 3_600_000))
				.signWith(Keys.hmacShaKeyFor(secret.getBytes())).compact();
	}
}
