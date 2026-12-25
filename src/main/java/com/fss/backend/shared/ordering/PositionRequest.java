package com.fss.backend.shared.ordering;

import java.util.UUID;

/**
 * Body of {@code PUT /api/admin/<resource>/{id}/position}: exactly one anchor. {@code beforeId} places the row
 * immediately before that row, {@code afterId} immediately after it.
 */
public record PositionRequest(UUID beforeId, UUID afterId) {}
