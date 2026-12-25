package com.fss.backend.shared.ordering;

import java.util.UUID;

/** The moved row and the {@code sortOrder} it now has. */
public record PositionResult(UUID id, int sortOrder) {}
