package com.spotilike.userservice.exception.auth;

import com.spotilike.shared.exception.base.BaseException;
import com.spotilike.shared.exception.base.ErrorType;

import java.util.Map;

public class TokenNotValidException extends BaseException {

    public TokenNotValidException() {
        super(
                "Refresh token has been revoked or consumed",
                ErrorType.TOKEN_REVOKED
        );
    }

    public TokenNotValidException(Long userId) {
        super(
                "Refresh token has been revoked or consumed",
                ErrorType.TOKEN_REVOKED,
                Map.of("userId", userId)
        );
    }
}