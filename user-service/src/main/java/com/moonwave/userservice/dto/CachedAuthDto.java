package com.moonwave.userservice.dto;

import com.moonwave.userservice.dto.response.UserDto;

public record CachedAuthDto(
        String accessToken,

        String refreshToken,

        UserDto userDto
) {}
