package com.fss.backend.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fss.backend.auth.AuthRepository;
import com.fss.backend.support.FakeDrive;
import com.fss.backend.support.TestImages;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The application with Google Drive configured, talking to a local stand-in for Google. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DriveBackupIntegrationTest extends MongoIntegrationTest {
    private static final FakeDrive DRIVE = new FakeDrive();
    private static final String ROOT = "Sao luu IT";
    private static final String STATUS = "/api/admin/backups/drive";
    private static final String RUN = "/api/admin/backups/drive/run";
    private static final String RUNS = "/api/admin/backups/drive/runs";

    @Autowired
    private AuthRepository admins;

    @DynamicPropertySource
    static void driveProperties(DynamicPropertyRegistry registry) {
        registry.add("app.backup.drive.client-id", () -> "it-client");
        registry.add("app.backup.drive.client-secret", () -> "it-secret");
        registry.add("app.backup.drive.refresh-token", () -> "it-refresh-token");
        registry.add("app.backup.drive.folder-name", () -> ROOT);
        registry.add("app.backup.drive.database-retention", () -> "2");
        registry.add("app.backup.drive.token-url", () -> DRIVE.baseUrl() + "/token");
        registry.add("app.backup.drive.api-base-url", DRIVE::baseUrl);
        registry.add("app.backup.drive.upload-base-url", DRIVE::baseUrl);
        registry.add("app.backup.drive.retry-delay", () -> "PT0.001S");
        // Only runs started by the tests: the schedule would otherwise start one of its own.
        registry.add("app.backup.drive.initial-delay-ms", () -> "3600000");
    }

    @AfterAll
    static void stopDrive() {
        DRIVE.close();
    }

    @BeforeEach
    void cleanStart() {
        DRIVE.reset();
        mongo.dropCollection("backup_state");
        mongo.dropCollection("backup_runs");
        adminToken = tokenFor("ADMIN");
    }

    @Test
    void manualRunUploadsTheDatabaseEveryPastMonthAndTheCurrentMonthSoFar() throws Exception {
        String current = uploadImage(TestImages.png(20, 10, false), "this-month.png").get("path").asText();
        String older = storeOldImage("2018-07-21");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        String month = today.toString().substring(0, 7);
        String partialName = "images-" + month + "-den-ngay-" + String.format("%02d", today.getDayOfMonth()) + ".zip";

        JsonNode before = body(mvc.perform(admin(get(STATUS))).andExpect(status().isOk()).andReturn()).get("data");
        assertTrue(before.get("configured").asBoolean());
        assertFalse(before.get("running").asBoolean());
        assertTrue(before.get("lastRun").isNull() && before.get("folderUrl").isNull());

        JsonNode first = run();
        assertTrue(first.at("/lastRun/ok").asBoolean(), first.toString());
        assertEquals("MANUAL", first.at("/lastRun/trigger").asText());
        assertEquals(today.toString(), first.get("lastDatabaseDay").asText());
        assertTrue(first.get("folderUrl").asText().startsWith("https://drive.google.com/drive/folders/id-"));
        assertTrue(first.at("/lastRun/startedAt").asText().matches("\\d{4}-\\d{2}-\\d{2}T.*Z"), first.at("/lastRun/startedAt").asText());

        List<FakeDrive.Entry> databases = DRIVE.filesIn(ROOT, "Database");
        assertEquals(1, databases.size());
        assertTrue(databases.get(0).name().matches("database-" + today + "-\\d{4}\\.zip"), databases.get(0).name());
        List<String> dump = entries(databases.get(0).bytes());
        assertTrue(dump.contains("dump/fss_it/admin_users.bson") && dump.contains("manifest.json"), dump.toString());

        List<FakeDrive.Entry> images = DRIVE.filesIn(ROOT, "Ảnh");
        List<String> imageNames = images.stream().map(FakeDrive.Entry::name).toList();
        assertTrue(imageNames.contains("images-2018-07.zip") && imageNames.contains(partialName), imageNames.toString());
        assertTrue(entries(byName(images, "images-2018-07.zip").bytes()).contains("files/" + older));
        assertTrue(entries(byName(images, partialName).bytes()).contains("files/" + current));
        List<String> reported = first.at("/lastRun/files").findValuesAsText("name");
        assertEquals(databases.get(0).name(), reported.get(0));
        assertTrue(reported.containsAll(imageNames), reported.toString());
        // The summary of the backup page carries the same status.
        assertTrue(body(mvc.perform(admin(get("/api/admin/backups"))).andExpect(status().isOk()).andReturn())
                .at("/data/drive/lastRun/ok").asBoolean());

        String finishedMonthId = byName(images, "images-2018-07.zip").id();
        String partialId = byName(images, partialName).id();
        run();
        run();

        assertEquals(2, DRIVE.filesIn(ROOT, "Database").size(), "only the newest database backups are kept");
        List<FakeDrive.Entry> after = DRIVE.filesIn(ROOT, "Ảnh");
        assertEquals(finishedMonthId, byName(after, "images-2018-07.zip").id(), "a finished month is uploaded once");
        assertEquals(1, after.stream().filter(file -> file.name().equals(partialName)).count(), "the unfinished month is replaced");
        assertNotEquals(partialId, byName(after, partialName).id());
        assertEquals(3, DRIVE.entries().stream().filter(FakeDrive.Entry::folder).count(), "folders are reused: " + DRIVE.entries());

        // Every run left one record in the history, newest first.
        JsonNode history = body(mvc.perform(admin(get(RUNS))).andExpect(status().isOk()).andReturn()).get("data");
        assertEquals(3, history.get("total").asInt(), history.toString());
        JsonNode newest = history.at("/items/0");
        assertEquals("SUCCESS", newest.get("status").asText());
        assertEquals("MANUAL", newest.get("trigger").asText());
        assertFalse(newest.get("requestedBy").asText().isBlank());
        assertEquals(List.of(DRIVE.filesIn(ROOT, "Database").stream().map(FakeDrive.Entry::name).sorted().toList().get(1), partialName),
                newest.get("files").findValuesAsText("name"));
        assertTrue(newest.get("totalBytes").asLong() > 0 && !newest.get("finishedAt").isNull());
        assertTrue(history.at("/items/2/files").findValuesAsText("name").contains("images-2018-07.zip"),
                "the first run also uploaded the finished months");
        assertTrue(history.at("/items/0/startedAt").asText().compareTo(history.at("/items/2/startedAt").asText()) > 0);
        JsonNode secondPage = body(mvc.perform(admin(get(RUNS).param("page", "2").param("limit", "2")))
                .andExpect(status().isOk()).andReturn()).get("data");
        assertEquals(1, secondPage.get("items").size());
        assertEquals(2, secondPage.get("totalPages").asInt());
    }

    @Test
    void failedRunIsReportedAndOnlyFullAdminsMayStartOne() throws Exception {
        DRIVE.tokenError = "invalid_grant";
        JsonNode failed = run();
        assertFalse(failed.at("/lastRun/ok").asBoolean());
        assertTrue(failed.at("/lastRun/message").asText().contains("google-drive-setup.py"), failed.toString());
        assertTrue(failed.get("lastDatabaseDay").isNull(), "nothing reached Drive, so the day is still due");
        assertTrue(DRIVE.entries().isEmpty());

        // A run that the server never finished (still "running" while nothing holds the lease) is listed as failed.
        mongo.insert(new Document("_id", "cut-short").append("trigger", "SCHEDULED").append("status", "RUNNING")
                .append("startedAt", Date.from(Instant.now().minusSeconds(86_400))), "backup_runs");
        JsonNode history = body(mvc.perform(admin(get(RUNS))).andExpect(status().isOk()).andReturn()).get("data");
        assertEquals(2, history.get("total").asInt(), history.toString());
        assertEquals("FAILED", history.at("/items/0/status").asText());
        assertTrue(history.at("/items/0/message").asText().contains("google-drive-setup.py"));
        assertTrue(history.at("/items/0/files").isEmpty());
        assertEquals("cut-short", history.at("/items/1/id").asText());
        assertEquals("FAILED", history.at("/items/1/status").asText());
        assertTrue(history.at("/items/1/message").asText().contains("bị ngắt"));
        assertTrue(history.at("/items/1/requestedBy").isNull());
        mvc.perform(admin(get(RUNS).param("limit", "101"))).andExpect(status().isBadRequest());

        mvc.perform(post(RUN)).andExpect(status().isUnauthorized());
        mvc.perform(get(STATUS)).andExpect(status().isUnauthorized());
        mvc.perform(get(RUNS)).andExpect(status().isUnauthorized());
        adminToken = tokenFor("STAFF");
        mvc.perform(admin(post(RUN))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        mvc.perform(admin(get(STATUS))).andExpect(status().isForbidden());
        mvc.perform(admin(get(RUNS))).andExpect(status().isForbidden());
    }

    /** Starts a run and waits for it to end. */
    private JsonNode run() throws Exception {
        mvc.perform(admin(post(RUN))).andExpect(status().isOk());
        for (int i = 0; i < 300; i++) {
            JsonNode data = body(mvc.perform(admin(get(STATUS))).andExpect(status().isOk()).andReturn()).get("data");
            if (!data.get("running").asBoolean()) return data;
            Thread.sleep(50);
        }
        throw new AssertionError("the Drive backup did not finish");
    }

    /** A file from before the folders were split by month. */
    private String storeOldImage(String folder) throws IOException {
        String path = folder + "/" + UUID.randomUUID() + "-older.png";
        Path uploads = Path.of("build/tmp/it-uploads");
        Files.createDirectories(uploads.resolve(path).getParent());
        Files.write(uploads.resolve(path), TestImages.png(10, 10, false));
        mongo.getCollection("files").insertOne(new Document("_id", UUID.randomUUID()).append("path", path)
                .append("objectKey", path).append("status", "ACTIVE").append("sizeBytes", 123L));
        return path;
    }

    private static FakeDrive.Entry byName(List<FakeDrive.Entry> files, String name) {
        return files.stream().filter(file -> file.name().equals(name)).findFirst().orElseThrow(() -> new AssertionError(name + " not in " + files.stream().map(FakeDrive.Entry::name).toList()));
    }

    private static List<String> entries(byte[] zipBytes) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) names.add(entry.getName());
        }
        return names;
    }

    private String tokenFor(String role) {
        UUID id = UUID.randomUUID();
        admins.insertAdmin(id, "Drive " + role, unique("drive") + "@example.com", "x", role);
        return "Bearer " + jwtProvider.newAccessToken(id, role);
    }
}
