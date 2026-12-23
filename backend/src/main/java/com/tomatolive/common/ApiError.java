package com.tomatolive.common;

import java.time.Instant;
import java.util.Map;

public record ApiError(ErrorBody error) {
    public record ErrorBody(
            String code,
            String message,
            Map<String, Object> details,
            Instant timestamp,
            String path
    ) {}

    public static ApiError of(String code, String message, Map<String, Object> details, String path) {
        return new ApiError(new ErrorBody(code, message, details == null ? Map.of() : details, Instant.now(), path));
    }
}
