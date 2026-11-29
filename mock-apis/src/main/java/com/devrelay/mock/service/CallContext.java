package com.devrelay.mock.service;

/**
 * Identifies one inbound call. The engine sends Idempotency-Key as
 * {executionId}:{stepId}:{FORWARD|COMPENSATE}; when the key has that shape its parts are logged.
 */
public record CallContext(String operation, String idempotencyKey) {

    public String describe() {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return "executionId=- stepId=- idempotencyKey=-";
        }
        String[] parts = idempotencyKey.split(":");
        if (parts.length == 3) {
            return "executionId=" + parts[0] + " stepId=" + parts[1] + " kind=" + parts[2];
        }
        return "executionId=- stepId=- idempotencyKey=" + idempotencyKey;
    }
}
