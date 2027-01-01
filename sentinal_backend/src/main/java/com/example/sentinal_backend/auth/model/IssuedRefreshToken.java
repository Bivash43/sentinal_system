package com.example.sentinal_backend.auth.model;

import com.example.sentinal_backend.user.model.AppUser;

import java.time.Instant;

public record IssuedRefreshToken(
        String rawToken,
        AppUser user,
        Instant expiryDate
) {
}
