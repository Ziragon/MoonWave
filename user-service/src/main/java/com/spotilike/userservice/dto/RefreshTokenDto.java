package com.spotilike.userservice.dto;

import com.spotilike.userservice.model.User;

public record RefreshTokenDto(
        User user,

        String tokenString
) {}
