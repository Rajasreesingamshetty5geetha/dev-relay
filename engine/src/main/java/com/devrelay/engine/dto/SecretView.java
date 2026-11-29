package com.devrelay.engine.dto;

import java.time.Instant;

public record SecretView(String name, Instant createdAt) {
}
