package com.fss.backend.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fss.backend.support.FakeDrive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DriveClientTest {
    private static final String SECRET = "client-secret-value";
    private static final String REFRESH_TOKEN = "refresh-token-value";

    private final FakeDrive drive = new FakeDrive();
    @TempDir
    Path temp;

    @AfterEach
    void stop() {
        drive.close();
    }

    @Test
    void createsEachFolderOnceAndListsAndDeletesFiles() throws IOException {
        DriveClient client = client(REFRESH_TOKEN);
        String root = client.ensureFolder("Shop's backups", "root");
        assertEquals(root, client.ensureFolder("Shop's backups", "root"), "an existing folder is reused");
        String inner = client.ensureFolder("Database", root);
        assertEquals(inner, client.ensureFolder("Database", root));
        assertEquals(2, drive.entries().size());

        Path small = file("small.zip", 1000);
        DriveClient.DriveFile uploaded = client.upload(small, "database-1.zip", inner);
        assertEquals("database-1.zip", uploaded.name());
        assertEquals(1000, uploaded.sizeBytes());
        assertEquals(List.of(uploaded), client.list(inner), "folders are not listed as files");
        assertEquals(List.of(), client.list(root));

        client.delete(uploaded.id());
        assertEquals(List.of(), client.list(inner));
        assertEquals(1, drive.tokenRequests.size(), "the access token is reused");
        assertTrue(drive.tokenRequests.get(0).contains("grant_type=refresh_token"));
    }

    @Test
    void uploadsLargeFilesInChunksAndRecoversFromFailedAndHalfKeptChunks() throws IOException {
        DriveClient client = client(REFRESH_TOKEN);
        String folder = client.ensureFolder("Ảnh", "root");
        int size = DriveClient.CHUNK_BYTES * 2 + 123_457;
        Path large = file("large.zip", size);

        drive.failChunks.set(2);
        drive.keepHalfOfNextChunk = true;
        DriveClient.DriveFile uploaded = client.upload(large, "images-2026-11.zip", folder);

        assertEquals(size, uploaded.sizeBytes());
        assertArrayEquals(Files.readAllBytes(large), drive.filesIn("Ảnh").get(0).bytes(), "nothing lost or sent twice");
        assertTrue(drive.chunkRanges.contains("bytes */" + size), "after a failure the client asks how far Google got");
        assertTrue(drive.chunkRanges.stream().anyMatch(range -> range.startsWith("bytes " + DriveClient.CHUNK_BYTES / 2 + "-")),
                "and continues from there: " + drive.chunkRanges);
    }

    @Test
    void givesUpWhenChunksKeepFailing() throws IOException {
        DriveClient client = client(REFRESH_TOKEN);
        String folder = client.ensureFolder("Database", "root");
        drive.failChunks.set(100);

        DriveClient.DriveException failure = assertThrows(DriveClient.DriveException.class,
                () -> client.upload(file("x.zip", 5000), "database-2.zip", folder));
        assertTrue(failure.getMessage().contains("HTTP 503"), failure.getMessage());
        assertFalse(failure.authorizationLost());
        assertEquals(List.of(), drive.filesIn("Database"), "an unfinished upload leaves no file");
    }

    @Test
    void revokedAccessIsReportedWithoutLeakingCredentials() {
        drive.tokenError = "invalid_grant";
        DriveClient.DriveException failure = assertThrows(DriveClient.DriveException.class,
                () -> client(REFRESH_TOKEN).ensureFolder("Backups", "root"));

        assertTrue(failure.authorizationLost());
        assertTrue(failure.getMessage().contains("invalid_grant"), failure.getMessage());
        assertFalse(failure.getMessage().contains(SECRET) || failure.getMessage().contains(REFRESH_TOKEN));
    }

    @Test
    void accessRevokedWhileATokenIsStillCachedIsNoticedOnTheNextCall() {
        DriveClient client = client(REFRESH_TOKEN);
        String folder = client.ensureFolder("Backups", "root");

        drive.tokenError = "invalid_grant";
        DriveClient.DriveException failure = assertThrows(DriveClient.DriveException.class, () -> client.list(folder));
        assertTrue(failure.authorizationLost(), failure.getMessage());

        drive.tokenError = null;
        assertEquals(List.of(), client.list(folder), "works again once access is granted again");
    }

    @Test
    void isOffUntilEveryCredentialIsSet() {
        assertTrue(client(REFRESH_TOKEN).configured());
        assertFalse(client(" ").configured());
        assertThrows(DriveClient.DriveException.class, () -> client("").list("root"));
        assertEquals(0, drive.tokenRequests.size(), "Google is not called without credentials");
    }

    private DriveClient client(String refreshToken) {
        return new DriveClient(new ObjectMapper(), "client-id", SECRET, refreshToken, drive.baseUrl() + "/token", drive.baseUrl(),
                drive.baseUrl(), Duration.ofMillis(1));
    }

    private Path file(String name, int size) throws IOException {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return Files.write(temp.resolve(name), bytes);
    }
}
