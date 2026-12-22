package com.spotilike.userservice.service;

import com.spotilike.userservice.config.JwtProperties;
import com.spotilike.userservice.dto.RefreshTokenDto;
import com.spotilike.userservice.exception.auth.TokenExpiredException;
import com.spotilike.userservice.exception.auth.TokenNotValidException;
import com.spotilike.userservice.exception.auth.TokenNotFoundException;
import com.spotilike.userservice.exception.resource.UserNotFoundException;
import com.spotilike.userservice.model.RefreshToken;
import com.spotilike.userservice.model.User;
import com.spotilike.userservice.repository.RefreshTokenRepository;
import com.spotilike.userservice.repository.UserRepository;
import com.spotilike.userservice.util.TokenHashUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.*;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RefreshTokenServiceTest {

    private static final Instant FIXED_INSTANT =
            Instant.parse("2025-01-15T12:00:00Z");
    private static final ZoneId ZONE = ZoneId.of("UTC");
    private static final long REFRESH_EXPIRATION_MS = 604_800_000L; // 7 days

    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    @Mock
    private UserRepository userRepository;

    private RefreshTokenService refreshTokenService;

    private User testUser;

    @BeforeEach
    void setUp() {
        Clock fixedClock = Clock.fixed(FIXED_INSTANT, ZONE);
        JwtProperties properties = new JwtProperties(
                "404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970",
                Duration.ofHours(1),
                new JwtProperties.RefreshToken(
                        Duration.ofDays(7),
                        Duration.ofSeconds(30)
                )
        );
        refreshTokenService = new RefreshTokenService(
                refreshTokenRepository,
                userRepository,
                fixedClock,
                properties
        );

        testUser = User.builder()
                .id(1L)
                .username("testuser")
                .email("test@mail.com")
                .build();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(FIXED_INSTANT, ZONE);
    }

    private RefreshToken buildToken(String clearToken, OffsetDateTime revokedAt, OffsetDateTime expiresAt) {
        return RefreshToken.builder()
                .id(1L)
                .user(testUser)
                .familyId(java.util.UUID.randomUUID())
                .tokenHash(TokenHashUtil.hash(clearToken))
                .ipAddress("127.0.0.1")
                .deviceInfo("Test-Device")
                .revokedAt(revokedAt)
                .expiresAt(expiresAt)
                .build();
    }

    @Nested
    @DisplayName("createRefreshToken")
    class CreateRefreshToken {

        @Test
        @DisplayName("Successful token create and revoking old tokens")
        void shouldRevokeOldTokensAndSaveNewToken() {
            when(userRepository.findById(1L)).thenReturn(Optional.of(testUser));

            refreshTokenService.createRefreshToken(1L, "127.0.0.1", "Same-Device");

            verify(refreshTokenRepository).revokeByUserIdAndDeviceInfo(1L, "Same-Device");

            ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
            verify(refreshTokenRepository).save(captor.capture());

            RefreshToken saved = captor.getValue();
            assertThat(saved.getRevokedAt()).isNull();
            assertThat(saved.getExpiresAt()).isEqualTo(now().plusNanos(REFRESH_EXPIRATION_MS * 1_000_000));
        }

        @Test
        @DisplayName("Throws UserNotFoundException for user who does not exist")
        void shouldThrowWhenUserNotFound() {
            when(userRepository.findById(999L))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> refreshTokenService
                    .createRefreshToken(999L, "127.0.0.1", "Device"))
                    .isInstanceOf(UserNotFoundException.class);

            verify(refreshTokenRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("rotateRefreshToken")
    class RotateRefreshToken {

        @Test
        @DisplayName("Returns new token and marks old token as consumed")
        void shouldRotateSuccessfully() {
            String clearToken = "valid-token";
            RefreshToken oldToken = buildToken(clearToken, null, now().plusHours(1));

            when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(oldToken));

            RefreshTokenDto newToken = refreshTokenService.rotateRefreshToken(clearToken, "127.0.0.1", "Device");

            assertThat(newToken).isNotNull();
            assertThat(oldToken.getConsumedAt()).isEqualTo(now());

            verify(refreshTokenRepository, times(2)).save(any(RefreshToken.class));
        }

        @Test
        @DisplayName("Reuse attack: revokes all tokens by family")
        void shouldRevokeFamilyOnReuseAttack() {
            String clearToken = "stolen-token";
            RefreshToken oldToken = buildToken(clearToken, null, now().plusHours(1));
            // Don't match for grace period
            oldToken.setConsumedAt(now().minusMinutes(1));

            when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(oldToken));

            assertThatThrownBy(() -> refreshTokenService.rotateRefreshToken(clearToken, "127.0.0.1", "Device"))
                    .isInstanceOf(TokenNotValidException.class);

            verify(refreshTokenRepository).revokeByFamilyId(oldToken.getFamilyId());
        }
    }

    @Nested
    @DisplayName("validateRefreshToken")
    class ValidateRefreshToken {

        @Test
        @DisplayName("Successful rotation")
        void shouldReturnTokenWhenValid() {
            String clearToken = "valid-token";

            RefreshToken token = buildToken(clearToken, null, now().plusHours(1));

            when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(token));

            RefreshToken result = refreshTokenService.validateRefreshToken(1L, clearToken);

            assertThat(result.getRevokedAt()).isNull();
        }

        @Test
        @DisplayName("Invalid userId returns AccessDenied")
        void shouldThrowWhenUserIdNotMatch() {
            String clearToken = "fake-token";

            RefreshToken token = buildToken(clearToken, null, now().plusHours(1));

            when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(token));

            assertThatThrownBy(() -> refreshTokenService.validateRefreshToken(2L, clearToken))
                    .isInstanceOf(TokenNotValidException.class);
        }

        @Test
        @DisplayName("Revoked tokens revokes all tokens and throws TokenNotValidException")
        void shouldRevokeAllAndThrowWhenRevoked() {
            String clearToken = "revoked-token";
            RefreshToken token = buildToken(clearToken, now().minusDays(1), now().plusHours(1));

            when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(token));

            assertThatThrownBy(() -> refreshTokenService.validateRefreshToken(null, clearToken))
                    .isInstanceOf(TokenNotValidException.class);
        }

        @Test
        @DisplayName("Expired token throws TokenExpiredException")
        void shouldMarkRevokedAndThrowWhenExpired() {
            String clearToken = "expired-token";
            RefreshToken token = buildToken(clearToken, null, now().minusMinutes(5));

            when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(token));

            assertThatThrownBy(() -> refreshTokenService.validateRefreshToken(null, clearToken))
                    .isInstanceOf(TokenExpiredException.class);
        }

        @Test
        @DisplayName("Token not found throws exception")
        void shouldThrowWhenNotFound() {
            when(refreshTokenRepository.findByTokenHash(anyString()))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> refreshTokenService
                    .validateRefreshToken(null, "unknown-token"))
                    .isInstanceOf(TokenNotFoundException.class);
        }
    }

    @Nested
    @DisplayName("revokeToken")
    class RevokeToken {

        @Test
        @DisplayName("Existing token gets revoked")
        void shouldRevokeExistingToken() {
            String clearToken = "existing-token";
            RefreshToken token = buildToken(clearToken, null, now().plusHours(1));

            when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(token));

            refreshTokenService.revokeToken(clearToken);

            assertThat(token.getRevokedAt()).isEqualTo(now());
            verify(refreshTokenRepository).save(token);
        }

        @Test
        @DisplayName("Non-existing token does not throws or save anything")
        void shouldDoNothingWhenTokenNotFound() {
            when(refreshTokenRepository.findByTokenHash(anyString()))
                    .thenReturn(Optional.empty());

            refreshTokenService.revokeToken("nonexistent");

            verify(refreshTokenRepository, never()).save(any());
        }
    }
}
