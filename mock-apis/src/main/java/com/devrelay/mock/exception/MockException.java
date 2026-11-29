package com.devrelay.mock.exception;

import org.springframework.http.HttpStatus;

/** A deliberate, well-formed error answer from a mock service. */
public class MockException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Integer retryAfterSeconds;

    public MockException(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    public MockException(HttpStatus status, String code, String message, Integer retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public Integer getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    public static MockException badRequest(String message) {
        return new MockException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", message);
    }

    public static MockException notFound(String code, String message) {
        return new MockException(HttpStatus.NOT_FOUND, code, message);
    }
}
