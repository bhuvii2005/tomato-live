package com.tomato.live.common;

import java.util.Map;

public record ErrorResponse(ErrorBody error) {

    public record ErrorBody(
            String code,
            String message,
            Map<String, Object> details,
            String requestId
    ) {}

    public static ErrorResponse of(String code, String message, Map<String, Object> details, String requestId) {
        return new ErrorResponse(new ErrorBody(code, message, details, requestId));
    }
}
