package com.tomato.live.common.security;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** Static access to the authenticated caller of the current request. */
public final class CurrentUser {

    private CurrentUser() {
    }

    /** The current caller (built from the verified JWT), or 401 UNAUTHENTICATED if there is none. */
    public static AuthUser get() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AuthUser user) {
            return user;
        }
        throw new ApiException(ErrorCode.UNAUTHENTICATED, "Authentication required");
    }
}
