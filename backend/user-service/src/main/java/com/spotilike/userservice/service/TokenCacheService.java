package com.spotilike.userservice.service;

import com.spotilike.userservice.dto.CachedAuthDto;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;

/**
 * Grace Perion realisation
 * rotateRefresh caching the generated tokens by token hash with TTL 30 sec
 * During 30 seconds the user can resend the old refresh token and get a pair of old tokens cached at Redis
 */
@Service
@RequiredArgsConstructor
public class TokenCacheService {

    private static final String CACHE_KEY_PREFIX = "grace_period:";
    private static final Duration TTL = Duration.ofSeconds(30);

    private final RedisTemplate<String, CachedAuthDto> redisTemplate;

    public Optional<CachedAuthDto> getByHash(String tokenHash) {
        return Optional.ofNullable(redisTemplate.opsForValue().get(buildKey(tokenHash)));
    }

    public void cacheTokens(CachedAuthDto value, String tokenHash) {
        redisTemplate.opsForValue().set(buildKey(tokenHash), value, TTL);
    }

    private String buildKey(String tokenHash) {
        return CACHE_KEY_PREFIX + tokenHash;
    }
}
