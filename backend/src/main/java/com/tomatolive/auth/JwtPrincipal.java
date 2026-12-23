package com.tomatolive.auth;

import java.util.UUID;

public record JwtPrincipal(UUID userId, String email, UserRole role) {}
