package com.tomato.live.auth;

import java.util.UUID;

public record AuthenticatedUser(
        UUID id,
        Role role,
        String email,
        String name
) {}
