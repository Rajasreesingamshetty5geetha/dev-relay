package com.devrelay.mock.dto;

import java.math.BigDecimal;

public record ChargeRequest(String orderId, BigDecimal amount) {
}
