package com.fss.backend.backup;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.List;

public final class BackupDtos {
    private BackupDtos() {
    }

    /** {@code imageMonths}: the months an image backup can be limited to, newest first. */
    public record Summary(int collections, long documents, long images, long imageBytes, boolean running,
                          List<ImageMonthSummary> imageMonths) {}

    /** {@code month} is {@code yyyy-MM}. */
    public record ImageMonthSummary(String month, long images, long imageBytes) {}

    /**
     * Everything a browser needs to build the image backup itself, straight from the public image host: the guide to
     * put in the archive and each image's path (its name in the archive, under {@code files/}) and public URL.
     * {@code month} is set when the list holds a single month.
     */
    public record ImageList(String guide, String month, List<ImageFile> files) {}

    public record ImageFile(String path, String url, Long sizeBytes) {}

    /** {@code month} ({@code yyyy-MM}) limits an image backup to one month; it has no meaning for the database. */
    public record TicketRequest(@NotNull BackupType type, @Pattern(regexp = ImageMonth.PATTERN) String month) {}

    public record Ticket(String ticket, long expiresInSeconds) {}
}
