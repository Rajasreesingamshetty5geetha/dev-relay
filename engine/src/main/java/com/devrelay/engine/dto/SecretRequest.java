package com.devrelay.engine.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record SecretRequest(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_]{1,64}", message = "must match [A-Za-z0-9_]{1,64}") String name,
        @NotNull @Size(max = 8192) String value) {
}
