package com.spotilike.userservice.service;

import com.spotilike.userservice.dto.RefreshTokenDto;
import com.spotilike.userservice.dto.CachedAuthDto;
import com.spotilike.userservice.dto.response.AuthResponse;
import com.spotilike.userservice.dto.response.UserDto;
import com.spotilike.userservice.exception.auth.InvalidCredentialsException;
import com.spotilike.userservice.model.User;
import com.spotilike.userservice.util.TokenHashUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    private final UserService userService;
    private final RefreshTokenService refreshTokenService;
    private final JwtService jwtService;
    private final TokenCacheService tokenCacheService;
    private final PasswordEncoder passwordEncoder;

    @Transactional
    public AuthResponse register(String email,
                                 String rawPassword,
                                 String username,
                                 String ip,
                                 String device) {

        User user = userService.createUser(email, rawPassword, username);

        String accessToken  = jwtService.generateToken(user);
        String refreshToken = refreshTokenService
                .createRefreshToken(user.getId(), ip, device);

        return new AuthResponse(
                accessToken,
                refreshToken,
                jwtService.getExpirationTime(),
                UserDto.from(user)
        );
    }

    @Transactional
    public AuthResponse login(String email,
                              String rawPassword,
                              String ip,
                              String device) {

        User user = userService.findByEmail(email);

        if (!passwordEncoder.matches(rawPassword, user.getPasswordHash())) {
            throw new InvalidCredentialsException();
        }

        String accessToken  = jwtService.generateToken(user);
        String refreshToken = refreshTokenService
                .createRefreshToken(user.getId(), ip, device);

        return new AuthResponse(
                accessToken,
                refreshToken,
                jwtService.getExpirationTime(),
                UserDto.from(user)
        );
    }

    @Transactional
    public AuthResponse refreshToken(String oldRefreshToken, String ip, String device) {

        String oldTokenHash = TokenHashUtil.hash(oldRefreshToken);

        // Grace Period check - returns the old pair of tokens if exists in Redis
        Optional<CachedAuthDto> cachedTokens = tokenCacheService.getByHash(oldTokenHash);
        if (cachedTokens.isPresent()) {
            log.info("Grace period HIT in Redis for token hash {}", oldTokenHash);
            CachedAuthDto authDto = cachedTokens.get();

            return new AuthResponse(
                    authDto.accessToken(),
                    authDto.refreshToken(),
                    jwtService.getExpirationTime(),
                    authDto.userDto()
            );
        }

        // Default token rotation
        RefreshTokenDto tokenDto = refreshTokenService
                .rotateRefreshToken(oldRefreshToken, ip, device);

        User user = tokenDto.user();
        String accessToken = jwtService.generateToken(user);

        // Token + UserDTO caching
        tokenCacheService.cacheTokens(
                new CachedAuthDto(accessToken, tokenDto.tokenString(), UserDto.from(user)),
                oldTokenHash
        );

        return new AuthResponse(
                accessToken,
                tokenDto.tokenString(),
                jwtService.getExpirationTime(),
                UserDto.from(user)
        );
    }

    @Transactional
    public void logout(String refreshToken) {
        refreshTokenService.revokeToken(refreshToken);
    }

    @Transactional
    public void logoutAll(Long userId) {
        refreshTokenService.revokeAllUserTokens(userId);
    }

    @Transactional
    public void logoutOthers(Long userId, String refreshToken) {
        refreshTokenService.revokeAllOthers(userId, refreshToken);
    }
}
