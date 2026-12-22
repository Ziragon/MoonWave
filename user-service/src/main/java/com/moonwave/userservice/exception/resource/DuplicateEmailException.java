package com.moonwave.userservice.exception.resource;

import com.moonwave.shared.exception.base.BaseException;
import com.moonwave.shared.exception.base.ErrorType;

public class DuplicateEmailException extends BaseException {

    public DuplicateEmailException() {
        super(
                "Email already registered",
                ErrorType.DUPLICATE_EMAIL
        );
    }
}