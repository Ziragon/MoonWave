package com.moonwave.userservice.exception.auth;

import com.moonwave.shared.exception.base.BaseException;
import com.moonwave.shared.exception.base.ErrorType;

public class TokenNotFoundException extends BaseException {

    public TokenNotFoundException() {
        super("Refresh token not found", ErrorType.TOKEN_NOT_FOUND);
    }
}