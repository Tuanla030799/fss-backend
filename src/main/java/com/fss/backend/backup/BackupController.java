package com.fss.backend.backup;

import com.fss.backend.common.ApiResponse;
import com.fss.backend.common.ClientAddress;
import com.fss.backend.common.PageResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

@RestController
@RequestMapping("/api")
public class BackupController {
    private static final ZoneId SHOP_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm");

    private final BackupService service;

    public BackupController(BackupService service) {
        this.service = service;
    }

    @GetMapping("/admin/backups")
    public ApiResponse<BackupDtos.Summary> summary() {
        return ApiResponse.ok("OK", service.summary());
    }

    @GetMapping("/admin/backups/images")
    public ApiResponse<BackupDtos.ImageList> images(
            @RequestParam(required = false) @Pattern(regexp = ImageMonth.PATTERN) String month, HttpServletRequest request) {
        return ApiResponse.ok("OK", service.imageList(month, ClientAddress.of(request)));
    }

    @GetMapping("/admin/backups/drive")
    public ApiResponse<BackupDtos.DriveStatus> drive() {
        return ApiResponse.ok("OK", service.driveStatus());
    }

    @GetMapping("/admin/backups/drive/runs")
    public ApiResponse<PageResult<BackupDtos.DriveRunRecord>> driveRuns(@RequestParam(defaultValue = "1") @Min(1) int page,
                                                                         @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return ApiResponse.ok("OK", service.driveRuns(page, limit));
    }

    /** Answers at once; the upload runs in the background and its result is read from the status. */
    @PostMapping("/admin/backups/drive/run")
    public ApiResponse<BackupDtos.DriveStatus> runDrive() {
        return ApiResponse.ok("OK", service.runDriveBackup());
    }

    @PostMapping("/admin/backups/tickets")
    public ApiResponse<BackupDtos.Ticket> ticket(@Valid @RequestBody BackupDtos.TicketRequest request) {
        return ApiResponse.ok("OK", service.issueTicket(request));
    }

    /**
     * Outside {@code /api/admin/**} because it is authorized by the one-time ticket, not by a bearer token. Written on
     * the request thread: a StreamingResponseBody would be cut by the async request timeout.
     */
    @GetMapping("/backups/download")
    public void download(@RequestParam String ticket, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        BackupTickets.Grant grant = service.redeem(ticket);
        var out = response.getOutputStream();
        service.start();
        String name = "thepocketshoes-" + grant.type().name().toLowerCase(Locale.ROOT) + "-"
                + (grant.month() == null ? "" : "thang-" + grant.month() + "-")
                + ZonedDateTime.now(SHOP_ZONE).format(TIMESTAMP) + ".zip";
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString());
        service.stream(grant, out, ClientAddress.of(request));
    }

    /**
     * Rethrown past the global handler, which would append a JSON error to the archive and end the response normally.
     * Tomcat closes the connection instead, so the browser reports a failed download.
     */
    @ExceptionHandler(BackupStreamException.class)
    void abortConnection(BackupStreamException ex) {
        throw ex;
    }
}
