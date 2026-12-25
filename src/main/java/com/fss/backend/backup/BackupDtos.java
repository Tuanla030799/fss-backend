package com.fss.backend.backup;

import jakarta.validation.constraints.NotNull;

public final class BackupDtos {
    private BackupDtos() {
    }

    public record Summary(int collections, long documents, long images, long imageBytes, boolean running) {}

    public record TicketRequest(@NotNull BackupType type) {}

    public record Ticket(String ticket, long expiresInSeconds) {}
}
