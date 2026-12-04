package dev.allay.bridge;

import java.util.Set;

/** Who a session authenticated as, and what it may do. */
public record Principal(String name, Set<Scope> scopes) {}
