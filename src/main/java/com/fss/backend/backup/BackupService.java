package com.fss.backend.backup;

import com.fss.backend.auth.AdminUser;
import com.fss.backend.auth.AuthRepository;
import com.fss.backend.auth.CurrentAdmin;
import com.fss.backend.common.ApiException;
import com.fss.backend.common.ErrorCode;
import com.fss.backend.common.PageResult;
import com.fss.backend.file.FileDocument;
import com.fss.backend.file.FileUrlService;
import com.fss.backend.notification.TelegramNotifier;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.fss.backend.backup.BackupDtos.Summary;
import static com.fss.backend.backup.BackupDtos.Ticket;

@Service
public class BackupService {
    private static final Logger log = LoggerFactory.getLogger(BackupService.class);
    /** {@code super_admin} is the bootstrap account, {@code ADMIN} is the role assigned in the admin UI. */
    private static final List<String> ALLOWED_ROLES = List.of("super_admin", "ADMIN");

    private final BackupArchiver archiver;
    private final MongoTemplate mongo;
    private final AuthRepository admins;
    private final CurrentAdmin currentAdmin;
    private final FileUrlService fileUrls;
    private final TelegramNotifier telegram;
    private final DriveBackupService driveBackups;
    private final BackupTickets tickets = new BackupTickets(Clock.systemUTC());
    /** One at a time: a backup keeps a request thread and storage bandwidth busy for minutes on a small dyno. */
    private final AtomicBoolean running = new AtomicBoolean();

    BackupService(BackupArchiver archiver, MongoTemplate mongo, AuthRepository admins, CurrentAdmin currentAdmin,
                  FileUrlService fileUrls, TelegramNotifier telegram, DriveBackupService driveBackups) {
        this.fileUrls = fileUrls;
        this.telegram = telegram;
        this.driveBackups = driveBackups;
        this.archiver = archiver;
        this.mongo = mongo;
        this.admins = admins;
        this.currentAdmin = currentAdmin;
    }

    public Summary summary() {
        requireFullAdmin(currentAdmin.idOrNull());
        List<String> collections = archiver.collections();
        long documents = collections.stream().mapToLong(name -> mongo.getCollection(name).estimatedDocumentCount()).sum();
        Document files = mongo.aggregate(Aggregation.newAggregation(
                Aggregation.match(BackupArchiver.storedFiles()),
                Aggregation.group().count().as("images").sum("sizeBytes").as("bytes")
        ), FileDocument.class, Document.class).getUniqueMappedResult();
        long images = files == null ? 0 : ((Number) files.get("images")).longValue();
        long bytes = files == null ? 0 : ((Number) files.get("bytes")).longValue();
        return new Summary(collections.size(), documents, images, bytes, running.get(), archiver.imageMonths(), driveBackups.status());
    }

    public BackupDtos.DriveStatus driveStatus() {
        requireFullAdmin(currentAdmin.idOrNull());
        return driveBackups.status();
    }

    public PageResult<BackupDtos.DriveRunRecord> driveRuns(int page, int limit) {
        requireFullAdmin(currentAdmin.idOrNull());
        return driveBackups.runs(page, limit);
    }

    /** Starts the same run as the schedule, plus the images of the current month so far. */
    public BackupDtos.DriveStatus runDriveBackup() {
        UUID adminId = currentAdmin.idOrNull();
        requireFullAdmin(adminId);
        if (!driveBackups.configured()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.BACKUP_DRIVE_NOT_CONFIGURED,
                    "Chưa kết nối Google Drive. Hãy chạy scripts/google-drive-setup.py để cấp quyền trước.");
        }
        if (!driveBackups.startManually(accountOf(adminId))) throw inProgress();
        return driveBackups.status();
    }

    /** The same images, in the same order, as the image archive written by this server. */
    public BackupDtos.ImageList imageList(String month, String clientAddress) {
        UUID adminId = currentAdmin.idOrNull();
        requireFullAdmin(adminId);
        List<BackupDtos.ImageFile> files = archiver.imageFiles(month).stream()
                .map(file -> new BackupDtos.ImageFile(file.path(), fileUrls.publicUrl(file.path()), file.sizeBytes()))
                .toList();
        // The admin page asks for this list only when the download button is pressed.
        announce(imagesLabel(month) + " (trình duyệt tải thẳng từ máy chủ ảnh)", adminId, clientAddress);
        return new BackupDtos.ImageList(BackupGuides.images(month), month, files);
    }

    public Ticket issueTicket(BackupDtos.TicketRequest request) {
        BackupType type = request.type();
        String month = type == BackupType.IMAGES ? request.month() : null;
        UUID adminId = currentAdmin.idOrNull();
        requireFullAdmin(adminId);
        // Checked here too, so the usual case is reported in the admin page and not by the download itself.
        if (running.get()) throw inProgress();
        return new Ticket(tickets.issue(type, month, adminId), BackupTickets.TTL.toSeconds());
    }

    BackupTickets.Grant redeem(String ticket) {
        BackupTickets.Grant grant = tickets.redeem(ticket);
        if (grant == null) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCode.BACKUP_TICKET_INVALID,
                    "Liên kết tải đã hết hạn hoặc đã được dùng. Hãy quay lại trang quản trị và bấm tải lại.");
        }
        requireFullAdmin(grant.adminId());
        return grant;
    }

    /** Reserves the single backup slot; every successful call must be followed by {@link #stream}. */
    void start() {
        if (!running.compareAndSet(false, true)) throw inProgress();
    }

    void stream(BackupTickets.Grant grant, OutputStream out, String clientAddress) {
        long startedAt = System.currentTimeMillis();
        log.info("Backup started type={} month={} adminId={}", grant.type(), grant.month(), grant.adminId());
        announce(switch (grant.type()) {
            case DATABASE -> "Cơ sở dữ liệu (khách hàng, đơn hàng, tài khoản quản trị)";
            case IMAGES -> imagesLabel(grant.month());
        }, grant.adminId(), clientAddress);
        try {
            switch (grant.type()) {
                case DATABASE -> archiver.writeDatabase(out);
                case IMAGES -> archiver.writeImages(out, grant.month());
            }
            log.info("Backup finished type={} adminId={} ({} ms)", grant.type(), grant.adminId(),
                    System.currentTimeMillis() - startedAt);
        } catch (ClientGoneException ex) {
            log.info("Backup download cancelled by the client type={}", grant.type());
        } catch (IOException | RuntimeException ex) {
            log.error("Backup failed type={}", grant.type(), ex);
            throw new BackupStreamException("Backup failed", ex);
        } finally {
            running.set(false);
        }
    }

    private static String imagesLabel(String month) {
        return month == null ? "Ảnh" : "Ảnh tháng " + ImageMonth.label(month);
    }

    /** Best effort: a notice that cannot be prepared must not stop the backup itself. */
    private void announce(String what, UUID adminId, String clientAddress) {
        try {
            telegram.backupDownloaded(what, accountOf(adminId), clientAddress);
        } catch (RuntimeException ex) {
            log.warn("Could not announce a backup download: {}", ex.toString());
        }
    }

    private String accountOf(UUID adminId) {
        AdminUser admin = admins.findAdminById(adminId);
        return admin == null ? String.valueOf(adminId) : admin.name() + " (" + admin.email() + ")";
    }

    private void requireFullAdmin(UUID adminId) {
        AdminUser admin = adminId == null ? null : admins.findAdminById(adminId);
        if (admin == null || ALLOWED_ROLES.stream().noneMatch(role -> role.equalsIgnoreCase(admin.role()))) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCode.ACCESS_DENIED,
                    "Chỉ tài khoản Quản trị viên được sao lưu dữ liệu.");
        }
    }

    private static ApiException inProgress() {
        return new ApiException(HttpStatus.CONFLICT, ErrorCode.BACKUP_IN_PROGRESS,
                "Đang có một lượt sao lưu khác chạy, vui lòng chờ tải xong rồi thử lại.");
    }
}
