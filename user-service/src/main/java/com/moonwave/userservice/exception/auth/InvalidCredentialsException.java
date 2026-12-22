package com.moonwave.userservice.exception.auth;

import com.moonwave.shared.exception.base.BaseException;
import com.moonwave.shared.exception.base.ErrorType;

public class InvalidCredentialsException extends BaseException {

    public InvalidCredentialsException() {
        super("Invalid email or password",
                ErrorType.INVALID_CREDENTIALS);
    }
}