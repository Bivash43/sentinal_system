package com.example.sentinal_backend.auth.exception;

import org.springframework.http.HttpStatus;

public class RefreshTokenException extends RuntimeException {

    private final HttpStatus status;

    public RefreshTokenException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public static RefreshTokenException unauthorized(String message) {
        return new RefreshTokenException(HttpStatus.UNAUTHORIZED, message);
    }

    public static RefreshTokenException forbidden(String message) {
        return new RefreshTokenException(HttpStatus.FORBIDDEN, message);
    }
}
