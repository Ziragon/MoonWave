package com.moonwave.userservice.dto;

import com.moonwave.userservice.model.User;

public record RefreshTokenDto(
        User user,

        String tokenString
) {}
