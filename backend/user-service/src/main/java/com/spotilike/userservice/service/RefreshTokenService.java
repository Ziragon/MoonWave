package com.spotilike.userservice.service;

import com.spotilike.userservice.dto.RefreshTokenDto;
import com.spotilike.userservice.exception.auth.TokenNotValidException;
import com.spotilike.userservice.exception.auth.TokenNotFoundException;
import com.spotilike.userservice.model.RefreshToken;
import com.spotilike.userservice.model.User;
import com.spotilike.userservice.exception.auth.TokenExpiredException;
import com.spotilike.userservice.exception.resource.UserNotFoundException;
import com.spotilike.userservice.repository.RefreshTokenRepository;
import com.spotilike.userservice.repository.UserRepository;
import com.spotilike.userservice.util.TokenHashUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
public class RefreshTokenService {

    private final RefreshTokenRepository refreshTokenRepository;
    private final UserRepository userRepository;
    private final Clock clock;
    private final long refreshExpiration;

    public RefreshTokenService(
            RefreshTokenRepository refreshTokenRepository,
            UserRepository userRepository,
            Clock clock,
            @Value("${application.security.jwt.refresh-token.expiration}") long refreshExpiration) {

        this.refreshTokenRepository = refreshTokenRepository;
        this.userRepository = userRepository;
        this.clock = clock;
        this.refreshExpiration = refreshExpiration;
    }

    @Transactional(readOnly = true)
    public Optional<RefreshToken> findByToken(String clearToken) {
        return lookupByToken(clearToken);
    }

    @Transactional
    public String createRefreshToken(Long userId, String ipAddress,
                                     String deviceInfo) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new UserNotFoundException(userId));

        int revoked = refreshTokenRepository
                .revokeByUserIdAndDeviceInfo(userId, deviceInfo);

        if (revoked > 0) {
            log.info("Revoked {} old token(s) for user {} on device {}",
                    revoked, userId, deviceInfo);
        }

        String clearToken = UUID.randomUUID().toString();

        RefreshToken refreshToken = RefreshToken.builder()
                .user(user)
                .tokenHash(TokenHashUtil.hash(clearToken))
                .ipAddress(ipAddress)
                .deviceInfo(deviceInfo)
                .familyId(UUID.randomUUID())
                .expiresAt(OffsetDateTime.now(clock)
                        .plus(refreshExpiration, ChronoUnit.MILLIS))
                .build();

        refreshTokenRepository.save(refreshToken);
        return clearToken;
    }

    @Transactional
    public RefreshTokenDto rotateRefreshToken(String clearToken, String ipAddress, String deviceInfo) {

        RefreshToken oldToken = validateRefreshToken(null, clearToken);

        UUID familyId = oldToken.getFamilyId();

        oldToken.setConsumedAt(OffsetDateTime.now(clock));
        refreshTokenRepository.save(oldToken);

        String newClearToken = UUID.randomUUID().toString();

        RefreshToken newToken = RefreshToken.builder()
                .user(oldToken.getUser())
                .familyId(familyId)
                .tokenHash(TokenHashUtil.hash(newClearToken))
                .ipAddress(ipAddress)
                .deviceInfo(deviceInfo)
                .expiresAt(OffsetDateTime.now(clock).plus(refreshExpiration, ChronoUnit.MILLIS))
                .build();

        refreshTokenRepository.save(newToken);

        return new RefreshTokenDto(oldToken.getUser(), newClearToken);
    }

    public RefreshToken validateRefreshToken(Long userId, String clearToken) {

        RefreshToken token = lookupByToken(clearToken)
                .orElseThrow(() -> {
                    log.warn("Refresh token not found");
                    return new TokenNotFoundException();
                });

        if (userId != null && !token.getUser().getId().equals(userId)) {
            log.warn("SECURITY: User {} tried to revoke sessions for token belonging to user {}",
                    userId, token.getUser().getId());
            throw new AccessDeniedException("You don't have permission to manage this session");
        }

        // Reuse of token detection
        if (!token.isValid()) {
            log.warn("SECURITY: Security violation by token detected (revoked={} / consumed={}) for family {}",
                    token.getRevokedAt(), token.getConsumedAt(), token.getFamilyId());

            int revoked = refreshTokenRepository.revokeByFamilyId(token.getFamilyId());
            log.warn("SECURITY: Revoked {} tokens in family {}", revoked, token.getFamilyId());

            throw new TokenNotValidException();
        }

        if (token.getExpiresAt().isBefore(OffsetDateTime.now(clock))) {
            log.info("Expired refresh token for user {}", token.getUser().getId());
            throw new TokenExpiredException("refresh");
        }

        return token;
    }

    @Transactional
    public void revokeToken(String clearToken) {
        lookupByToken(clearToken).ifPresentOrElse(
                token -> {
                    token.setRevokedAt(OffsetDateTime.now(clock));
                    refreshTokenRepository.save(token);
                    log.info("Token revoked for user {}",
                            token.getUser().getId());
                },
                () -> log.debug("Token to revoke not found")
        );
    }

    @Transactional
    public void revokeAllUserTokens(Long userId) {
        revokeAllTokens(userId);
    }

    @Transactional
    public void revokeAllOthers(Long userId, String refreshToken) {
        RefreshToken token = validateRefreshToken(userId, refreshToken);
        int count = refreshTokenRepository.revokeAllOthers(userId, token.getTokenHash());
        log.info("Revoke others: Revoked {} token(s) for user {}", count, userId);
    }

    private Optional<RefreshToken> lookupByToken(String clearToken) {
        return refreshTokenRepository
                .findByTokenHash(TokenHashUtil.hash(clearToken));
    }

    private void revokeAllTokens(Long userId) {
        int count = refreshTokenRepository.revokeAllByUserId(userId);
        log.info("Revoke all: Revoked {} token(s) for user {}", count, userId);
    }
}