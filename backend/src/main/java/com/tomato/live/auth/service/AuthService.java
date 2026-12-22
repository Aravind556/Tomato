package com.tomato.live.auth.service;

import com.tomato.live.auth.dto.AuthDtos.LoginRequest;
import com.tomato.live.auth.dto.AuthDtos.LoginResponse;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.security.JwtService;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    /** Compared against when the email is unknown, so both failure paths cost one bcrypt check. */
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.dummyHash = passwordEncoder.encode("dummy-password-for-timing");
    }

    public LoginResponse login(LoginRequest request) {
        Optional<User> user = users.findLoginUser(request.email().trim());
        String hash = user.map(User::getPasswordHash).orElse(dummyHash);
        boolean matches = passwordEncoder.matches(request.password(), hash);
        if (user.isEmpty() || !matches) {
            log.info("event=login_failed");
            throw new ApiException(ErrorCode.UNAUTHENTICATED, "Invalid email or password");
        }
        User u = user.get();
        log.info("event=login_succeeded user_id={} role={}", u.getId(), u.getRole());
        return new LoginResponse(jwtService.issue(u.getId(), u.getRole()), u.getRole());
    }
}
