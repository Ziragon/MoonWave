package com.spotilike.userservice.controller;

import com.spotilike.userservice.dto.request.LoginRequest;
import com.spotilike.userservice.dto.request.RefreshRequest;
import com.spotilike.userservice.dto.request.RegisterRequest;
import com.spotilike.userservice.dto.response.AuthResponse;
import com.spotilike.shared.security.UserPrincipal;
import com.spotilike.userservice.service.AuthService;
import com.spotilike.userservice.util.RequestUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Authentication", description = "Эндпоинты для регистрации и логина")
public class AuthController {

    private final AuthService authService;

    @Operation(summary = "Регистрация нового пользователя", description = "Создает аккаунт и возвращает пару токенов")
    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(
            @Valid @RequestBody RegisterRequest req,
            HttpServletRequest httpReq
    ) {
        log.info("Registration attempt: email={}, ip={}, device={}",
                req.email(), RequestUtil.extractClientIp(httpReq), RequestUtil.extractDeviceInfo(httpReq));

        AuthResponse response = authService.register(
                req.email(),
                req.password(),
                req.username(),
                RequestUtil.extractClientIp(httpReq),
                RequestUtil.extractDeviceInfo(httpReq)
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @Operation(summary = "Вход в систему", description = "Аутентификация по email и паролю")
    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(
            @Valid @RequestBody LoginRequest req,
            HttpServletRequest httpReq
    ) {
        log.info("Login attempt: email={}, ip={}, device={}",
                req.email(), RequestUtil.extractClientIp(httpReq), RequestUtil.extractDeviceInfo(httpReq));

        AuthResponse response = authService.login(
                req.email(),
                req.password(),
                RequestUtil.extractClientIp(httpReq),
                RequestUtil.extractDeviceInfo(httpReq)
        );

        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Ротация токенов", description = "Получение новых refresh и access токенов")
    @PostMapping("/refresh")
    public ResponseEntity<AuthResponse> refresh(
            @Valid @RequestBody RefreshRequest req,
            HttpServletRequest httpReq
    ) {
        log.info("Token rotation attempt: ip={}, device={}",
                RequestUtil.extractClientIp(httpReq), RequestUtil.extractDeviceInfo(httpReq));

        AuthResponse response = authService.refreshToken(
                req.refreshToken(),
                RequestUtil.extractClientIp(httpReq),
                RequestUtil.extractDeviceInfo(httpReq)
        );

        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Выход с аккаунта", description = "Выход с аккаунта и отзыв текущего токена")
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            @Valid @RequestBody RefreshRequest req,
            HttpServletRequest httpReq
    ) {
        log.info("Logout attempt: ip={}, device={}",
                RequestUtil.extractClientIp(httpReq), RequestUtil.extractDeviceInfo(httpReq));

        authService.logout(req.refreshToken());

        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Закрытие всех сессий", description = "Выход с аккаунта и отзыв всех токенов пользователя")
    @PostMapping("/logout-all")
    public ResponseEntity<Void> logoutAll(
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest httpReq
    ) {
        log.info("Logout all attempt: user={}, ip={}, device={}",
                principal.userId(), RequestUtil.extractClientIp(httpReq), RequestUtil.extractDeviceInfo(httpReq));

        authService.logoutAll(principal.userId().longValue());

        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Закрытие всех сессий кроме текущей", description = "Отзыв всех токенов кроме текущего")
    @PostMapping("/logout-others")
    public ResponseEntity<Void> logoutOthers(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody RefreshRequest req,
            HttpServletRequest httpReq
    ) {
        log.info("Logout others attempt: user={}, ip={}, device={}",
                principal.userId(), RequestUtil.extractClientIp(httpReq), RequestUtil.extractDeviceInfo(httpReq));

        authService.logoutOthers(principal.userId().longValue(), req.refreshToken());

        return ResponseEntity.noContent().build();
    }

    @GetMapping("/test")
    public ResponseEntity<String> hello(@AuthenticationPrincipal UserPrincipal principal) {

        if (principal == null) {
            return ResponseEntity.ok("Hello, you're guest");
        }

        return ResponseEntity.ok("Hello, you're auth user: " + principal.email());
    }
}
