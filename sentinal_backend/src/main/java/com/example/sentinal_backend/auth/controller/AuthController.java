package com.example.sentinal_backend.auth.controller;

import com.example.sentinal_backend.auth.dto.request.LoginRequest;
import com.example.sentinal_backend.auth.dto.request.TokenRefreshRequest;
import com.example.sentinal_backend.auth.dto.response.LoginResponse;
import com.example.sentinal_backend.auth.dto.response.TokenRefreshResponse;
import com.example.sentinal_backend.auth.model.AppUserDetails;
import com.example.sentinal_backend.auth.model.IssuedRefreshToken;
import com.example.sentinal_backend.auth.service.AuthRateLimitService;
import com.example.sentinal_backend.auth.service.JwtService;
import com.example.sentinal_backend.auth.service.RefreshTokenService;
import com.example.sentinal_backend.user.model.AppUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;
    private final RefreshTokenService refreshTokenService;
    private final AuthRateLimitService authRateLimitService;

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest
    ) {
        authRateLimitService.enforceLoginLimit(httpRequest, request.getUsername());

        var authToken = new UsernamePasswordAuthenticationToken(request.getUsername(), request.getPassword());
        var authentication = authenticationManager.authenticate(authToken);
        var principal = (AppUserDetails) authentication.getPrincipal();
        var appUser = principal.getAppUser();

        String token = jwtService.generateToken(principal, appUser.getRole());
        IssuedRefreshToken refreshToken = refreshTokenService.createRefreshToken(appUser.getUsername());

        return ResponseEntity.ok(new LoginResponse(token, refreshToken.rawToken(), appUser.getUsername(), appUser.getRole()));
    }

    @PostMapping("/refresh")
    public ResponseEntity<TokenRefreshResponse> refreshtoken(
            @Valid @RequestBody TokenRefreshRequest request,
            HttpServletRequest httpRequest
    ) {
        authRateLimitService.enforceRefreshLimit(httpRequest);

        IssuedRefreshToken rotatedToken = refreshTokenService.rotateRefreshToken(request.getRefreshToken());
        AppUser appUser = rotatedToken.user();
        UserDetails userDetails = new AppUserDetails(appUser);
        String token = jwtService.generateToken(userDetails, appUser.getRole());
        return ResponseEntity.ok(new TokenRefreshResponse(token, rotatedToken.rawToken()));
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logoutUser(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof UserDetails userDetails) {
            refreshTokenService.deleteByUserUsername(userDetails.getUsername());
            return ResponseEntity.ok("Log out successful");
        }
        return ResponseEntity.badRequest().body("No active user session");
    }
}
