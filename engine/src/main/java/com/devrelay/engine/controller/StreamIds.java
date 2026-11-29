package com.devrelay.engine.controller;

final class StreamIds {

    private StreamIds() {
    }

    /** Parses a Last-Event-ID header; anything that is not a non-negative number is ignored. */
    static Long parse(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            long id = Long.parseLong(header.trim());
            return id < 0 ? null : id;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
