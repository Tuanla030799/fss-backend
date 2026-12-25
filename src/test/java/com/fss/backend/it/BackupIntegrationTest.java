package com.fss.backend.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fss.backend.auth.AuthRepository;
import com.fss.backend.support.TestImages;
import org.bson.BsonBinaryReader;
import org.bson.Document;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.DocumentCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BackupIntegrationTest extends MongoIntegrationTest {
    private static final String SUMMARY = "/api/admin/backups";
    private static final String TICKETS = "/api/admin/backups/tickets";
    private static final String IMAGES = "/api/admin/backups/images";
    private static final String DOWNLOAD = "/api/backups/download";

    @Autowired
    private AuthRepository admins;

    @BeforeEach
    void loginAsAdmin() {
        adminToken = tokenFor("ADMIN");
    }

    @Test
    void onlyFullAdminsMayBackUp() throws Exception {
        mvc.perform(get(SUMMARY)).andExpect(status().isUnauthorized());
        mvc.perform(jsonBody(post(TICKETS), Map.of("type", "DATABASE"))).andExpect(status().isUnauthorized());

        String unknownAdmin = "Bearer " + jwtProvider.newAccessToken(UUID.randomUUID(), "super_admin");
        for (String token : new String[]{tokenFor("STAFF"), tokenFor("operator"), unknownAdmin}) {
            adminToken = token;
            mvc.perform(admin(get(SUMMARY))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
            mvc.perform(admin(jsonBody(post(TICKETS), Map.of("type", "DATABASE")))).andExpect(status().isForbidden());
        }
        adminToken = tokenFor("super_admin");
        mvc.perform(admin(get(SUMMARY))).andExpect(status().isOk());
    }

    @Test
    void ticketIsRequiredAndWorksOnce() throws Exception {
        mvc.perform(get(DOWNLOAD)).andExpect(status().isBadRequest());
        mvc.perform(get(DOWNLOAD).param("ticket", "guess")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("BACKUP_TICKET_INVALID"));
        mvc.perform(admin(jsonBody(post(TICKETS), Map.of()))).andExpect(status().isBadRequest());
        mvc.perform(admin(jsonBody(post(TICKETS), Map.of("type", "OTHER")))).andExpect(status().isBadRequest());

        String ticket = ticket("DATABASE");
        mvc.perform(get(DOWNLOAD).param("ticket", ticket)).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Content-Disposition", containsString("thepocketshoes-database-")));
        mvc.perform(get(DOWNLOAD).param("ticket", ticket)).andExpect(status().isForbidden());
    }

    @Test
    void databaseBackupContainsExactDocumentsAndIndexesButNoSessions() throws Exception {
        mongo.getCollection("refresh_tokens").insertOne(new Document("_id", UUID.randomUUID()).append("token", unique("t")));
        UUID id = UUID.randomUUID();
        Document original = new Document("_id", id).append("name", "Giày thử nghiệm")
                .append("price", org.bson.types.Decimal128.parse("1250000.00"));
        mongo.getCollection("backup_probe").insertOne(original);
        try {
            Map<String, byte[]> zip = download("DATABASE");

            Document restored = null;
            ByteBuffer bson = ByteBuffer.wrap(zip.get("dump/fss_it/backup_probe.bson")).order(ByteOrder.LITTLE_ENDIAN);
            int documents = 0;
            while (bson.hasRemaining()) {
                byte[] one = new byte[bson.getInt(bson.position())];
                bson.get(one);
                restored = new DocumentCodec(com.mongodb.MongoClientSettings.getDefaultCodecRegistry())
                        .decode(new BsonBinaryReader(ByteBuffer.wrap(one)), DecoderContext.builder().build());
                documents++;
            }
            assertEquals(1, documents);
            assertEquals("Giày thử nghiệm", restored.getString("name"));
            assertEquals(original.get("price"), restored.get("price"));

            assertTrue(zip.containsKey("dump/fss_it/admin_users.bson"));
            JsonNode metadata = json.readTree(zip.get("dump/fss_it/admin_users.metadata.json"));
            assertEquals("admin_users", metadata.get("collectionName").asText());
            assertTrue(metadata.get("indexes").size() > 1);
            assertTrue(zip.keySet().stream().noneMatch(name -> name.contains("refresh_tokens")));
            assertEquals(1, json.readTree(zip.get("manifest.json")).at("/documents/backup_probe").asInt());
            assertTrue(new String(zip.get("HUONG-DAN-KHOI-PHUC.txt"), StandardCharsets.UTF_8)
                    .contains("--db=fss_it --drop dump/fss_it"));
        } finally {
            mongo.dropCollection("backup_probe");
        }
    }

    @Test
    void imageBackupContainsFilesAndReportsMissingOnes() throws Exception {
        String kept = uploadImage(TestImages.png(20, 10, false), "kept.png").get("path").asText();
        String lost = uploadImage(TestImages.png(10, 20, false), "lost.png").get("path").asText();
        String deleting = uploadImage(TestImages.png(10, 10, false), "deleting.png").get("path").asText();
        Path uploads = Path.of("build/tmp/it-uploads");
        Files.delete(uploads.resolve(lost));
        mongo.updateFirst(Query.query(Criteria.where("path").is(deleting)),
                org.springframework.data.mongodb.core.query.Update.update("status", "DELETING"), "files");

        Map<String, byte[]> zip = download("IMAGES");

        assertArrayEquals(Files.readAllBytes(uploads.resolve(kept)), zip.get("files/" + kept));
        assertFalse(zip.containsKey("files/" + lost));
        assertFalse(zip.containsKey("files/" + deleting));
        String report = new String(zip.get("ANH-BI-THIEU.txt"), StandardCharsets.UTF_8);
        assertTrue(report.contains("files/" + lost));
        assertFalse(report.contains(kept));
        JsonNode manifest = json.readTree(zip.get("manifest.json"));
        assertEquals(zip.keySet().stream().filter(name -> name.startsWith("files/")).count(), manifest.get("images").asLong());
        assertTrue(manifest.get("missing").asInt() >= 1);
    }

    @Test
    void imageListGivesPublicUrlsOfTheSameImagesForFullAdminsOnly() throws Exception {
        String kept = uploadImage(TestImages.png(20, 10, false), "listed.png").get("path").asText();
        String deleting = uploadImage(TestImages.png(10, 10, false), "not-listed.png").get("path").asText();
        mongo.updateFirst(Query.query(Criteria.where("path").is(deleting)),
                org.springframework.data.mongodb.core.query.Update.update("status", "DELETING"), "files");

        JsonNode data = body(mvc.perform(admin(get(IMAGES))).andExpect(status().isOk()).andReturn()).get("data");
        assertTrue(data.get("guide").asText().contains("KHÔI PHỤC"));
        java.util.List<String> paths = data.get("files").findValuesAsText("path");
        assertTrue(paths.contains(kept));
        assertFalse(paths.contains(deleting));
        assertEquals(paths.stream().sorted().distinct().toList(), paths, "sorted, each image once");
        for (JsonNode file : data.get("files")) {
            if (!file.get("path").asText().equals(kept)) continue;
            assertTrue(file.get("url").asText().endsWith("/" + kept), file.get("url").asText());
            assertTrue(file.get("sizeBytes").asLong() > 0);
        }
        assertTrue(data.get("month").isNull());
        // The archive written by the server holds exactly the listed images that can be read.
        Map<String, byte[]> zip = download("IMAGES");
        assertTrue(zip.containsKey("files/" + kept));

        mvc.perform(get(IMAGES)).andExpect(status().isUnauthorized());
        adminToken = tokenFor("STAFF");
        mvc.perform(admin(get(IMAGES))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }

    @Test
    void imagesCanBeBackedUpOneMonthAtATime() throws Exception {
        String current = uploadImage(TestImages.png(20, 10, false), "this-month.png").get("path").asText();
        assertTrue(current.matches("\\d{4}/\\d{2}/\\d{2}/.+"), "uploads go to year/month/day folders: " + current);
        String month = current.substring(0, 4) + "-" + current.substring(5, 7);
        // A file from before the folders were split by month.
        String older = "2019-03-09/" + UUID.randomUUID() + "-older.png";
        Path uploads = Path.of("build/tmp/it-uploads");
        Files.createDirectories(uploads.resolve(older).getParent());
        Files.write(uploads.resolve(older), TestImages.png(10, 10, false));
        mongo.getCollection("files").insertOne(new Document("_id", UUID.randomUUID()).append("path", older)
                .append("objectKey", older).append("status", "ACTIVE").append("sizeBytes", 123L));

        JsonNode months = body(mvc.perform(admin(get(SUMMARY))).andExpect(status().isOk()).andReturn()).at("/data/imageMonths");
        assertEquals(month, months.get(0).get("month").asText(), "newest month first");
        assertTrue(months.get(0).get("images").asLong() >= 1 && months.get(0).get("imageBytes").asLong() > 0);
        JsonNode march = null;
        for (JsonNode one : months) if (one.get("month").asText().equals("2019-03")) march = one;
        assertEquals(1, march.get("images").asLong());
        assertEquals(123, march.get("imageBytes").asLong());

        JsonNode list = body(mvc.perform(admin(get(IMAGES).param("month", "2019-03"))).andExpect(status().isOk()).andReturn()).get("data");
        assertEquals("2019-03", list.get("month").asText());
        assertEquals(java.util.List.of(older), list.get("files").findValuesAsText("path"));
        assertTrue(list.get("guide").asText().contains("tháng 03/2019"));

        MvcResult ticket = mvc.perform(admin(jsonBody(post(TICKETS), Map.of("type", "IMAGES", "month", "2019-03"))))
                .andExpect(status().isOk()).andReturn();
        MvcResult download = mvc.perform(get(DOWNLOAD).param("ticket", body(ticket).at("/data/ticket").asText()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", containsString("thepocketshoes-images-thang-2019-03-")))
                .andReturn();
        Map<String, byte[]> zip = unzip(download.getResponse().getContentAsByteArray());
        assertEquals(java.util.List.of("files/" + older), zip.keySet().stream().filter(name -> name.startsWith("files/")).toList());
        assertEquals("2019-03", json.readTree(zip.get("manifest.json")).get("month").asText());
        assertTrue(download("IMAGES").containsKey("files/" + current), "the full backup still holds every month");

        for (String invalid : new String[]{"2019-13", "2019-3", "03/2019", ""}) {
            mvc.perform(admin(get(IMAGES).param("month", invalid))).andExpect(status().isBadRequest());
            mvc.perform(admin(jsonBody(post(TICKETS), Map.of("type", "IMAGES", "month", invalid)))).andExpect(status().isBadRequest());
        }
    }

    @Test
    void summaryCountsCollectionsAndImages() throws Exception {
        uploadImage(TestImages.png(20, 10, false), "count.png");
        JsonNode data = body(mvc.perform(admin(get(SUMMARY))).andExpect(status().isOk()).andReturn()).get("data");
        assertTrue(data.get("collections").asInt() > 3);
        assertTrue(data.get("documents").asLong() > 0);
        assertTrue(data.get("images").asLong() >= 1);
        assertTrue(data.get("imageBytes").asLong() > 0);
        assertFalse(data.get("running").asBoolean());
    }

    @Test
    void driveBackupIsOffUntilGoogleDriveIsConnected() throws Exception {
        JsonNode drive = body(mvc.perform(admin(get(SUMMARY))).andExpect(status().isOk()).andReturn()).at("/data/drive");
        assertFalse(drive.get("configured").asBoolean());
        assertFalse(drive.get("running").asBoolean());
        mvc.perform(admin(post("/api/admin/backups/drive/run"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BACKUP_DRIVE_NOT_CONFIGURED"));
    }

    private String tokenFor(String role) {
        UUID id = UUID.randomUUID();
        admins.insertAdmin(id, "Backup " + role, unique("backup") + "@example.com", "x", role);
        return "Bearer " + jwtProvider.newAccessToken(id, role);
    }

    private String ticket(String type) throws Exception {
        MvcResult result = mvc.perform(admin(jsonBody(post(TICKETS), Map.of("type", type)))).andExpect(status().isOk()).andReturn();
        return body(result).at("/data/ticket").asText();
    }

    private Map<String, byte[]> download(String type) throws Exception {
        byte[] bytes = mvc.perform(get(DOWNLOAD).param("ticket", ticket(type))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        return unzip(bytes);
    }

    private static Map<String, byte[]> unzip(byte[] bytes) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) entries.put(entry.getName(), zip.readAllBytes());
        }
        return entries;
    }
}
