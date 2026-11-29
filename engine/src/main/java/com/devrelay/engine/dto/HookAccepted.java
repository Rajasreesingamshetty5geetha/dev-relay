package com.devrelay.engine.dto;

import java.util.UUID;

public record HookAccepted(UUID executionId, boolean duplicate) {
}
