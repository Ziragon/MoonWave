package com.moonwave.userservice.exception.resource;

import com.moonwave.shared.exception.base.BaseException;
import com.moonwave.shared.exception.base.ErrorType;
import com.moonwave.userservice.model.enums.RoleName;

import java.util.Map;

public class RoleNotFoundException extends BaseException {

    public RoleNotFoundException(RoleName roleName) {
        super(
                "Role not found: " + roleName,
                ErrorType.ROLE_NOT_FOUND,
                Map.of("roleName", roleName)
        );
    }
}