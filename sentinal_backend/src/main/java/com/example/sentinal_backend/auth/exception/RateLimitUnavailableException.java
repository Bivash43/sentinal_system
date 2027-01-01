package com.example.sentinal_backend.auth.exception;

public class RateLimitUnavailableException extends RuntimeException {

    public RateLimitUnavailableException(String message) {
        super(message);
    }
}
