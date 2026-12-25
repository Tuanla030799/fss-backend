package com.fss.backend.backup;

import jakarta.validation.constraints.NotNull;

import java.util.List;

public final class BackupDtos {
    private BackupDtos() {
    }

    public record Summary(int collections, long documents, long images, long imageBytes, boolean running) {}

    /**
     * Everything a browser needs to build the image backup itself, straight from the public image host: the guide to
     * put in the archive and each image's path (its name in the archive, under {@code files/}) and public URL.
     */
    public record ImageList(String guide, List<ImageFile> files) {}

    public record ImageFile(String path, String url, Long sizeBytes) {}

    public record TicketRequest(@NotNull BackupType type) {}

    public record Ticket(String ticket, long expiresInSeconds) {}
}
