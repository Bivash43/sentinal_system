package com.example.sentinal_backend.auth.controller;

import com.example.sentinal_backend.AbstractIntegrationTest;
import com.example.sentinal_backend.auth.dto.request.LoginRequest;
import com.example.sentinal_backend.auth.dto.request.TokenRefreshRequest;
import com.example.sentinal_backend.auth.exception.RateLimitExceededException;
import com.example.sentinal_backend.auth.exception.RefreshTokenException;
import com.example.sentinal_backend.auth.model.AppUserDetails;
import com.example.sentinal_backend.auth.model.IssuedRefreshToken;
import com.example.sentinal_backend.auth.service.AppUserDetailsService;
import com.example.sentinal_backend.auth.service.AuthRateLimitService;
import com.example.sentinal_backend.auth.service.JwtService;
import com.example.sentinal_backend.auth.service.RefreshTokenService;
import com.example.sentinal_backend.user.model.AppUser;
import com.example.sentinal_backend.user.model.UserRole;
import com.example.sentinal_backend.user.service.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class AuthControllerTest extends AbstractIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @MockitoBean
    private AuthenticationManager authenticationManager;

    @MockitoBean
    private JwtService jwtService;

    @MockitoBean
    private UserService userService;

    @MockitoBean
    private RefreshTokenService refreshTokenService;

    @MockitoBean
    private AuthRateLimitService authRateLimitService;

    @MockitoBean
    private AppUserDetailsService appUserDetailsService;

    // We mock AuthenticationProvider to satisfy SecurityConfig
    @MockitoBean
    private AuthenticationProvider authenticationProvider;

    @BeforeEach
    public void setup() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(this.context).build();
    }

    @Test
    void shouldLoginSuccessfully() throws Exception {
        LoginRequest loginRequest = new LoginRequest();
        loginRequest.setUsername("testuser");
        loginRequest.setPassword("password123");

        UserRole role = UserRole.ANALYST;

        AppUser appUser = new AppUser();
        appUser.setUsername("testuser");
        appUser.setRole(role);

        AppUserDetails principal = new AppUserDetails(appUser);
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                principal, "password123", principal.getAuthorities());

        IssuedRefreshToken refreshToken = new IssuedRefreshToken(
                "refresh-token-123", appUser, Instant.now().plusSeconds(3600));

        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class))).thenReturn(auth);
        when(jwtService.generateToken(principal, role)).thenReturn("jwt-token-123");
        when(refreshTokenService.createRefreshToken("testuser")).thenReturn(refreshToken);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("jwt-token-123"))
                .andExpect(jsonPath("$.refreshToken").value("refresh-token-123"))
                .andExpect(jsonPath("$.username").value("testuser"));
    }

    @Test
    void shouldFailLoginValidationWhenFieldsEmpty() throws Exception {
        LoginRequest loginRequest = new LoginRequest();

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void shouldReturn429WithRetryAfterWhenLoginRateLimited() throws Exception {
        LoginRequest loginRequest = new LoginRequest();
        loginRequest.setUsername("testuser");
        loginRequest.setPassword("password123");

        doThrow(new RateLimitExceededException(42, "Too many authentication attempts. Please try again later."))
                .when(authRateLimitService).enforceLoginLimit(any(HttpServletRequest.class), eq("testuser"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "42"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.retryAfterSeconds").value(42));

        verifyNoInteractions(authenticationManager);
    }

    @Test
    void shouldReturn401WhenRefreshTokenExpiredOrUnknown() throws Exception {
        TokenRefreshRequest refreshRequest = new TokenRefreshRequest();
        refreshRequest.setRefreshToken("expired-token");

        when(refreshTokenService.rotateRefreshToken("expired-token"))
                .thenThrow(RefreshTokenException.unauthorized(
                        "Refresh token was expired. Please make a new signin request."));

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(refreshRequest)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"));
    }

    @Test
    void shouldReturn403WhenRefreshTokenBelongsToDisabledUser() throws Exception {
        TokenRefreshRequest refreshRequest = new TokenRefreshRequest();
        refreshRequest.setRefreshToken("disabled-user-token");

        when(refreshTokenService.rotateRefreshToken("disabled-user-token"))
                .thenThrow(RefreshTokenException.forbidden("User account is disabled."));

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(refreshRequest)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.message").value("User account is disabled."));
    }
}
