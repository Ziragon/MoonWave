package com.spotilike.userservice.service;

import com.spotilike.userservice.dto.TokenPairDto;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class TokenCacheService {

    private static final String CACHE_KEY_PREFIX = "token_pair:";
    private static final Duration TTL = Duration.ofSeconds(30);

    private final RedisTemplate<String, TokenPairDto> redisTemplate;

    public Optional<TokenPairDto> getByHash(String tokenHash) {
        return Optional.ofNullable(redisTemplate.opsForValue().get(buildKey(tokenHash)));
    }

    public void cacheTokens(TokenPairDto value, String tokenHash) {
        redisTemplate.opsForValue().set(buildKey(tokenHash), value, TTL);
    }

    public Boolean deleteByHash(String tokenHash) {
        return redisTemplate.delete(buildKey(tokenHash));
    }

    private String buildKey(String tokenHash) {
        return CACHE_KEY_PREFIX + tokenHash;
    }
}
