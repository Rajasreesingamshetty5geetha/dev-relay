package com.devrelay.engine.dto;

import java.util.UUID;

public record WorkflowCreated(UUID id, String name, int version, String webhookUrl, String webhookSecret) {
}
