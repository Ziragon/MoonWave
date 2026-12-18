package com.spotilike.userservice.dto;

import com.spotilike.userservice.dto.response.UserDto;

public record CachedAuthDto(
        String accessToken,

        String refreshToken,

        UserDto userDto
) {}
