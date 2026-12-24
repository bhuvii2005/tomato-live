package com.tomato.live.orders;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    @JsonCreator
    public static OrderStatus fromString(String value) {
        if (value == null) return null;
        return OrderStatus.valueOf(value.trim().toUpperCase());
    }

    public boolean isTerminal() {
        return this == DELIVERED || this == CANCELLED;
    }
}
