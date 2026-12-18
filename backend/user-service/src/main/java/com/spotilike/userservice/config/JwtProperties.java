package com.spotilike.userservice.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@ConfigurationProperties(prefix = "application.security.jwt")
@Validated
public record JwtProperties(
        @NotBlank String secretKey,
        @NotNull Duration expiration,
        @NotNull @Valid RefreshToken refreshToken
) {
    public record RefreshToken(
            @NotNull Duration expiration,
            @NotNull Duration gracePeriod
    ) {}
}
