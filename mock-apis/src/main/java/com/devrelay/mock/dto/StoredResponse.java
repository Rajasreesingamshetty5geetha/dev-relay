package com.devrelay.mock.dto;

/** The first response produced for an idempotency key, replayed verbatim for later calls. */
public record StoredResponse(int status, Object body) {
}
