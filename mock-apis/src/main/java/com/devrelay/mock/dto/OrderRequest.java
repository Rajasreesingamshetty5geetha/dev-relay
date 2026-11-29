package com.devrelay.mock.dto;

/** Body for calls keyed only by an order: inventory reserve and shipping create. */
public record OrderRequest(String orderId) {
}
