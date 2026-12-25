package com.fss.backend.backup;

import com.fss.backend.common.PageResult;
import com.fss.backend.notification.TelegramNotifier;
import jakarta.annotation.PreDestroy;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.fss.backend.backup.BackupDtos.DriveRun;
import static com.fss.backend.backup.BackupDtos.DriveRunRecord;
import static com.fss.backend.backup.BackupDtos.DriveStatus;
import static com.fss.backend.backup.BackupDtos.DriveUploadedFile;

/**
 * Copies backups to the owner's Google Drive without anyone having to remember it.
 *
 * <ul>
 *   <li>Database: once a week by default, {@code Database/database-<date>-<time>.zip}; only the newest ones are
 *       kept.</li>
 *   <li>Images: one archive per month, {@code Ảnh/images-<yyyy-MM>.zip}, uploaded once the month is over. A month
 *       that is missing in Drive is uploaded again, so the first run copies every month and a deleted archive comes
 *       back by itself.</li>
 *   <li>A run started by hand also uploads the current month so far, as {@code images-<yyyy-MM>-den-ngay-<dd>.zip};
 *       those are removed when the complete month is uploaded.</li>
 * </ul>
 *
 * The state lives in MongoDB (collection {@code backup_state}), so a restart neither repeats nor skips a day, and a
 * lease keeps two runs from overlapping. Every run also leaves one record in {@code backup_runs}: the history the
 * admin page lists.
 */
@Service
public class DriveBackupService {
    private static final Logger log = LoggerFactory.getLogger(DriveBackupService.class);
    static final String STATE_COLLECTION = "backup_state";
    static final String STATE_ID = "drive";
    static final String RUNS_COLLECTION = "backup_runs";
    private static final String RUNNING = "RUNNING";
    private static final String SUCCESS = "SUCCESS";
    private static final String FAILED = "FAILED";
    private static final String CUT_SHORT = "Lượt sao lưu bị ngắt giữa chừng vì máy chủ khởi động lại.";
    static final String DATABASE_FOLDER = "Database";
    static final String IMAGES_FOLDER = "Ảnh";
    private static final Pattern DATABASE_FILE = Pattern.compile("database-\\d{4}-\\d{2}-\\d{2}-\\d{4}\\.zip");
    private static final DateTimeFormatter DATABASE_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm");
    private static final String FOLDER_URL = "https://drive.google.com/drive/folders/";

    enum Trigger { SCHEDULED, MANUAL }

    private final DriveClient drive;
    private final BackupArchiver archiver;
    private final MongoTemplate mongo;
    private final TelegramNotifier telegram;
    private final ZoneId zone;
    private final String folderName;
    private final int databaseHour;
    private final int databaseIntervalDays;
    private final int databaseRetention;
    private final Duration lease;
    private final Duration retryAfter;
    /** One run at a time; a second request is refused instead of queued. */
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), task -> {
        Thread thread = new Thread(task, "drive-backup");
        thread.setDaemon(true);
        return thread;
    });

    DriveBackupService(DriveClient drive, BackupArchiver archiver, MongoTemplate mongo, TelegramNotifier telegram,
                       @Value("${app.time-zone}") String timeZone,
                       @Value("${app.backup.drive.folder-name}") String folderName,
                       @Value("${app.backup.drive.database-hour}") int databaseHour,
                       @Value("${app.backup.drive.database-interval-days}") int databaseIntervalDays,
                       @Value("${app.backup.drive.database-retention}") int databaseRetention,
                       @Value("${app.backup.drive.lease}") Duration lease,
                       @Value("${app.backup.drive.retry-after}") Duration retryAfter) {
        this.drive = drive;
        this.archiver = archiver;
        this.mongo = mongo;
        this.telegram = telegram;
        this.zone = ZoneId.of(timeZone);
        this.folderName = folderName.trim();
        this.databaseHour = databaseHour;
        this.databaseIntervalDays = Math.max(1, databaseIntervalDays);
        this.databaseRetention = Math.max(1, databaseRetention);
        this.lease = lease;
        this.retryAfter = retryAfter;
    }

    boolean configured() {
        return drive.configured();
    }

    DriveStatus status() {
        Document state = state();
        String folderId = state == null ? null : state.getString("rootFolderId");
        return new DriveStatus(configured(), running(state),
                folderId == null ? null : FOLDER_URL + folderId,
                state == null ? null : state.getString("lastDatabaseDay"),
                databaseHour, databaseIntervalDays, databaseRetention,
                state == null ? null : lastRun(state.get("lastRun", Document.class)));
    }

    private static boolean running(Document state) {
        Date leaseUntil = state == null ? null : state.getDate("leaseUntil");
        return leaseUntil != null && leaseUntil.toInstant().isAfter(Instant.now());
    }

    /** The history, newest first: one record per run, including the one under way. */
    PageResult<DriveRunRecord> runs(int page, int limit) {
        boolean running = running(state());
        Query query = new Query().with(Sort.by(Sort.Direction.DESC, "startedAt"));
        long total = mongo.count(query, RUNS_COLLECTION);
        List<DriveRunRecord> items = mongo.find(query.skip((long) (page - 1) * limit).limit(limit), Document.class, RUNS_COLLECTION)
                .stream().map(run -> record(run, running)).toList();
        return PageResult.of(items, page, limit, total);
    }

    private static DriveRunRecord record(Document run, boolean running) {
        List<DriveUploadedFile> files = files(run);
        String status = run.getString("status");
        String message = run.getString("message");
        // Still marked as running while no run holds the lease: the server stopped before it could write the result.
        if (RUNNING.equals(status) && !running) {
            status = FAILED;
            message = CUT_SHORT;
        }
        return new DriveRunRecord(String.valueOf(run.get("_id")), run.getString("trigger"), status, run.getString("requestedBy"),
                instant(run.getDate("startedAt")), instant(run.getDate("finishedAt")), message, files,
                files.stream().mapToLong(DriveUploadedFile::sizeBytes).sum());
    }

    /** Started by an admin; {@code false} when a run is already under way. */
    boolean startManually(String requestedBy) {
        return start(Trigger.MANUAL, requestedBy);
    }

    @Scheduled(fixedDelayString = "${app.backup.drive.check-interval-ms}", initialDelayString = "${app.backup.drive.initial-delay-ms}")
    void runWhenDue() {
        if (!configured()) return;
        try {
            Document state = state();
            Date lastFailure = state == null ? null : state.getDate("lastFailureAt");
            if (isDue(ZonedDateTime.now(zone), databaseHour, databaseIntervalDays, state == null ? null : state.getString("lastDatabaseDay"),
                    lastFailure == null ? null : lastFailure.toInstant(), retryAfter)) {
                start(Trigger.SCHEDULED, null);
            }
        } catch (RuntimeException ex) {
            log.warn("Could not check whether a Drive backup is due: {}", ex.toString());
        }
    }

    /**
     * From {@code hour} on, once {@code intervalDays} days have passed since the last database backup (a backup started
     * by hand counts too). After a failure the next try waits, so a problem that needs the owner (access revoked,
     * Drive full) is reported a few times a day and not every few minutes.
     */
    static boolean isDue(ZonedDateTime now, int hour, int intervalDays, String lastDatabaseDay, Instant lastFailure,
                         Duration retryAfter) {
        if (now.getHour() < hour) return false;
        if (lastDatabaseDay != null && now.toLocalDate().isBefore(LocalDate.parse(lastDatabaseDay).plusDays(intervalDays))) {
            return false;
        }
        return lastFailure == null || !now.toInstant().isBefore(lastFailure.plus(retryAfter));
    }

    private boolean start(Trigger trigger, String requestedBy) {
        if (!claimLease()) return false;
        try {
            worker.execute(() -> run(trigger, requestedBy));
            return true;
        } catch (RejectedExecutionException ex) {
            releaseLease();
            return false;
        }
    }

    private void run(Trigger trigger, String requestedBy) {
        Instant startedAt = Instant.now();
        List<DriveUploadedFile> uploaded = new ArrayList<>();
        log.info("Drive backup started trigger={}", trigger);
        String runId = openRecord(trigger, requestedBy, startedAt);
        try {
            String root = drive.ensureFolder(folderName, "root");
            update(new Update().set("rootFolderId", root));
            String databaseFolder = drive.ensureFolder(DATABASE_FOLDER, root);
            String imagesFolder = drive.ensureFolder(IMAGES_FOLDER, root);

            ZonedDateTime now = ZonedDateTime.now(zone);
            uploaded.add(backUpDatabase(databaseFolder, now));
            // Recorded before the images: a problem with one month's images must not repeat the database every hour.
            update(new Update().set("lastDatabaseDay", now.toLocalDate().toString()));
            backUpImages(imagesFolder, now, trigger == Trigger.MANUAL, uploaded);

            finish(runId, trigger, startedAt, true, "Đã sao lưu " + uploaded.size() + " file lên Google Drive.", uploaded, false);
            log.info("Drive backup finished trigger={} files={} ({} ms)", trigger, uploaded.size(),
                    Duration.between(startedAt, Instant.now()).toMillis());
            // A database copy made every day stays quiet; a person who pressed the button, a month of images or a
            // less frequent schedule gets a notice.
            if (trigger == Trigger.MANUAL || uploaded.size() > 1 || databaseIntervalDays > 1) {
                Map<String, Long> files = new LinkedHashMap<>();
                uploaded.forEach(file -> files.put(file.name(), file.sizeBytes()));
                telegram.backupUploaded(requestedBy, files);
            }
        } catch (IOException | RuntimeException ex) {
            // Cleared, so the result can still be written to MongoDB while the app shuts down.
            boolean interrupted = Thread.interrupted();
            String message = ownerMessage(ex, interrupted);
            finish(runId, trigger, startedAt, false, message, uploaded, !interrupted);
            if (interrupted) {
                log.warn("Drive backup interrupted by a shutdown trigger={}", trigger);
            } else {
                // ERROR on purpose: this is how the owner hears about it (Telegram error notice).
                log.error("Drive backup failed trigger={}: {}", trigger, message, ex);
            }
        } finally {
            releaseLease();
        }
    }

    private DriveUploadedFile backUpDatabase(String folderId, ZonedDateTime now) throws IOException {
        String name = "database-" + DATABASE_STAMP.format(now) + ".zip";
        DriveClient.DriveFile file = uploadArchive(name, folderId, archiver::writeDatabase);

        List<DriveClient.DriveFile> kept = drive.list(folderId).stream()
                .filter(candidate -> DATABASE_FILE.matcher(candidate.name()).matches())
                .sorted(Comparator.comparing(DriveClient.DriveFile::name).reversed())
                .toList();
        // The names sort by time, so everything after the newest ones is old.
        for (DriveClient.DriveFile old : kept.subList(Math.min(databaseRetention, kept.size()), kept.size())) {
            drive.delete(old.id());
        }
        return new DriveUploadedFile(file.name(), file.sizeBytes());
    }

    private void backUpImages(String folderId, ZonedDateTime now, boolean withCurrentMonth, List<DriveUploadedFile> uploaded)
            throws IOException {
        String current = YearMonth.from(now).toString();
        List<DriveClient.DriveFile> existing = drive.list(folderId);
        List<String> months = archiver.imageMonths().stream().map(BackupDtos.ImageMonthSummary::month).sorted().toList();
        for (String month : months) {
            int order = month.compareTo(current);
            if (order > 0 || (order == 0 && !withCurrentMonth)) continue;
            boolean complete = order < 0;
            String name = complete ? "images-" + month + ".zip"
                    : "images-" + month + "-den-ngay-" + String.format("%02d", now.getDayOfMonth()) + ".zip";
            if (complete && existing.stream().anyMatch(file -> file.name().equals(name))) continue;

            DriveClient.DriveFile file = uploadArchive(name, folderId, out -> archiver.writeImages(out, month));
            uploaded.add(new DriveUploadedFile(file.name(), file.sizeBytes()));
            // Earlier copies of this month (an unfinished month, or the same name) are now out of date.
            String partial = "images-" + month + "-den-ngay-";
            for (DriveClient.DriveFile old : existing) {
                boolean sameMonth = old.name().equals(name) || old.name().startsWith(partial);
                if (sameMonth && !old.id().equals(file.id())) drive.delete(old.id());
            }
        }
        // A month that has just ended may still have its "so far" copy while it has no images left to upload.
        for (DriveClient.DriveFile old : existing) {
            String month = partialMonth(old.name());
            if (month != null && month.compareTo(current) < 0 && !months.contains(month)) drive.delete(old.id());
        }
    }

    private static String partialMonth(String name) {
        return name.matches("images-\\d{4}-\\d{2}-den-ngay-\\d{2}\\.zip") ? name.substring("images-".length(), "images-".length() + 7) : null;
    }

    private interface ArchiveWriter {
        void write(OutputStream out) throws IOException;
    }

    /** Written to a temporary file first: Drive is only given complete archives, and a failed chunk can be re-read. */
    private DriveClient.DriveFile uploadArchive(String name, String folderId, ArchiveWriter writer) throws IOException {
        Path temp = Files.createTempFile("drive-backup-", ".zip");
        try {
            try (OutputStream out = Files.newOutputStream(temp)) {
                writer.write(out);
            }
            return drive.upload(temp, name, folderId);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** What the admin page shows; Vietnamese because the owner reads it. */
    private static String ownerMessage(Exception ex, boolean interrupted) {
        if (interrupted) return "Lượt sao lưu bị ngắt vì máy chủ khởi động lại. Hệ thống sẽ tự chạy lại sau.";
        if (ex instanceof DriveClient.DriveException drive && drive.authorizationLost()) {
            return "Google không còn chấp nhận quyền truy cập Drive (quyền bị thu hồi hoặc đã hết hạn). "
                    + "Hãy chạy lại scripts/google-drive-setup.py để cấp quyền lại.";
        }
        String detail = ex instanceof DriveClient.DriveException ? ex.getMessage() : ex.getClass().getSimpleName();
        // Google's wording for a full Drive ("The user's Drive storage quota has been exceeded").
        if (detail.toLowerCase(Locale.ROOT).contains("storage quota")) {
            return "Google Drive đã hết dung lượng. Hãy xoá bớt file trên Drive hoặc mua thêm dung lượng, rồi bấm sao lưu lại.";
        }
        return "Sao lưu lên Google Drive bị lỗi: " + detail;
    }

    /**
     * Adds this run to the history. The history is only a record: failing to write it must not stop the backup, so
     * the id is {@code null} then.
     */
    private String openRecord(Trigger trigger, String requestedBy, Instant startedAt) {
        try {
            // Only one run holds the lease, so a record still marked as running belongs to a run that was cut short.
            mongo.updateMulti(Query.query(Criteria.where("status").is(RUNNING)),
                    new Update().set("status", FAILED).set("message", CUT_SHORT), RUNS_COLLECTION);
            String id = UUID.randomUUID().toString();
            mongo.insert(new Document("_id", id)
                    .append("trigger", trigger.name())
                    .append("requestedBy", requestedBy)
                    .append("status", RUNNING)
                    .append("startedAt", Date.from(startedAt)), RUNS_COLLECTION);
            return id;
        } catch (RuntimeException ex) {
            log.warn("Could not add a Drive backup to the history: {}", ex.toString());
            return null;
        }
    }

    /** {@code delayRetry}: the failure will not go away by itself, so the next automatic try waits. */
    private void finish(String runId, Trigger trigger, Instant startedAt, boolean ok, String message,
                        List<DriveUploadedFile> uploaded, boolean delayRetry) {
        List<Document> files = uploaded.stream()
                .map(file -> new Document("name", file.name()).append("sizeBytes", file.sizeBytes()))
                .toList();
        Update update = new Update().set("lastRun", new Document("trigger", trigger.name())
                .append("startedAt", Date.from(startedAt))
                .append("finishedAt", new Date())
                .append("ok", ok)
                .append("message", message)
                .append("files", files));
        if (delayRetry) update.set("lastFailureAt", new Date());
        else update.unset("lastFailureAt");
        try {
            update(update);
            if (runId != null) {
                mongo.updateFirst(Query.query(Criteria.where("_id").is(runId)), new Update()
                        .set("status", ok ? SUCCESS : FAILED)
                        .set("finishedAt", new Date())
                        .set("message", message)
                        .set("files", files), RUNS_COLLECTION);
            }
        } catch (RuntimeException ex) {
            log.warn("Could not record the result of a Drive backup: {}", ex.toString());
        }
    }

    private static DriveRun lastRun(Document run) {
        if (run == null) return null;
        List<DriveUploadedFile> files = files(run);
        return new DriveRun(run.getString("trigger"), instant(run.getDate("startedAt")), instant(run.getDate("finishedAt")),
                Boolean.TRUE.equals(run.getBoolean("ok")), run.getString("message"), files);
    }

    private static List<DriveUploadedFile> files(Document run) {
        return run.getList("files", Document.class, List.of()).stream()
                .map(file -> new DriveUploadedFile(file.getString("name"), ((Number) file.get("sizeBytes")).longValue()))
                .toList();
    }

    private static Instant instant(Date date) {
        return date == null ? null : date.toInstant();
    }

    private Document state() {
        return mongo.findById(STATE_ID, Document.class, STATE_COLLECTION);
    }

    private void update(Update update) {
        mongo.upsert(byId(), update, STATE_COLLECTION);
    }

    private boolean claimLease() {
        Instant now = Instant.now();
        mongo.upsert(byId(), new Update().setOnInsert("createdAt", Date.from(now)), STATE_COLLECTION);
        Query free = Query.query(Criteria.where("_id").is(STATE_ID).orOperator(
                Criteria.where("leaseUntil").is(null), Criteria.where("leaseUntil").lt(Date.from(now))));
        return mongo.findAndModify(free, new Update().set("leaseUntil", Date.from(now.plus(lease))),
                FindAndModifyOptions.options().returnNew(true), Document.class, STATE_COLLECTION) != null;
    }

    private void releaseLease() {
        try {
            update(new Update().unset("leaseUntil"));
        } catch (RuntimeException ex) {
            log.warn("Could not release the Drive backup lease: {}", ex.toString());
        }
    }

    private static Query byId() {
        return Query.query(Criteria.where("_id").is(STATE_ID));
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}
