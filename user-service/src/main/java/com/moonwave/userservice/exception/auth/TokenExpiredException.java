package com.moonwave.userservice.exception.auth;

import com.moonwave.shared.exception.base.BaseException;
import com.moonwave.shared.exception.base.ErrorType;

import java.util.Map;

public class TokenExpiredException extends BaseException {

    // Передается тип токена (access, refresh)
    public TokenExpiredException(String tokenType) {
        super(
                tokenType + " token has expired",
                ErrorType.TOKEN_EXPIRED,
                Map.of("tokenType", tokenType)
        );
    }
}