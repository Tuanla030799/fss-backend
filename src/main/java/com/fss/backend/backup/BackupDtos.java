package com.fss.backend.backup;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.List;

public final class BackupDtos {
    private BackupDtos() {
    }

    /** {@code imageMonths}: the months an image backup can be limited to, newest first. */
    public record Summary(int collections, long documents, long images, long imageBytes, boolean running,
                          List<ImageMonthSummary> imageMonths, DriveStatus drive) {}

    /**
     * Automatic backups to Google Drive. {@code lastDatabaseDay} ({@code yyyy-MM-dd}, shop time) is the last day whose
     * database backup reached Drive; the next automatic one is due {@code databaseIntervalDays} days later, from
     * {@code databaseHour} on. {@code folderUrl} is known after the first run.
     */
    public record DriveStatus(boolean configured, boolean running, String folderUrl, String lastDatabaseDay,
                              int databaseHour, int databaseIntervalDays, int databaseRetention, DriveRun lastRun) {}

    /** {@code trigger}: {@code SCHEDULED} or {@code MANUAL}. {@code files}: what this run uploaded. */
    public record DriveRun(String trigger, Instant startedAt, Instant finishedAt, boolean ok, String message,
                           List<DriveUploadedFile> files) {}

    public record DriveUploadedFile(String name, long sizeBytes) {}

    /**
     * One line of the Drive backup history. {@code status}: {@code RUNNING}, {@code SUCCESS} or {@code FAILED}.
     * {@code requestedBy} is the admin account of a manual run, {@code null} for a scheduled one. {@code message} and
     * {@code finishedAt} are {@code null} while the run is under way.
     */
    public record DriveRunRecord(String id, String trigger, String status, String requestedBy, Instant startedAt,
                                 Instant finishedAt, String message, List<DriveUploadedFile> files, long totalBytes) {}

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
