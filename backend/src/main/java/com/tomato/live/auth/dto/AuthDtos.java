package com.tomato.live.auth.dto;

import com.tomato.live.common.security.Role;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Request and response bodies of {@code POST /api/auth/login}. */
public final class AuthDtos {

    private AuthDtos() {
    }

    public record LoginRequest(
            @NotBlank @Size(max = 320) String email,
            @NotBlank @Size(max = 200) String password) {
    }

    public record LoginResponse(String token, Role role) {
    }
}
