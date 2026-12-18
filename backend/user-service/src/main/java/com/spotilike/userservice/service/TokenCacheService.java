package com.spotilike.userservice.service;

import com.spotilike.userservice.config.JwtProperties;
import com.spotilike.userservice.dto.CachedAuthDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;

/**
 * Grace Period realisation
 * rotateRefresh caching the generated tokens by token hash with TTL 30 sec
 * During 30 seconds the user can resend the old refresh token and get a pair of old tokens cached at Redis
 */
@Service
@Slf4j
public class TokenCacheService {

    private static final String CACHE_KEY_PREFIX = "grace_period:";
    private final Duration ttl;
    private final RedisTemplate<String, CachedAuthDto> redisTemplate;

    public TokenCacheService(
            JwtProperties jwtProperties,
            RedisTemplate<String, CachedAuthDto> redisTemplate) {

        this.ttl = jwtProperties.refreshToken().gracePeriod();
        this.redisTemplate = redisTemplate;
    }

    public Optional<CachedAuthDto> getByHash(String tokenHash) {
        try {
            return Optional.ofNullable(redisTemplate.opsForValue().get(buildKey(tokenHash)));
        } catch (DataAccessException e) {
            log.warn("Redis unavailable during grace period lookup, falling back to DB: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void cacheTokens(CachedAuthDto value, String tokenHash) {
        try {
            redisTemplate.opsForValue().set(buildKey(tokenHash), value, ttl);
        } catch (DataAccessException e) {
            log.warn("Redis unavailable during grace period caching, continuing without cache: {}", e.getMessage());
        }
    }

    private String buildKey(String tokenHash) {
        return CACHE_KEY_PREFIX + tokenHash;
    }
}
