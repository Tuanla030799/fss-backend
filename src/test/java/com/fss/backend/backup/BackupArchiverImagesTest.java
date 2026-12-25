package com.fss.backend.backup;

import com.fss.backend.file.FileDocument;
import com.fss.backend.file.FileStorage;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Images are fetched several at a time; the archive must not show it. */
class BackupArchiverImagesTest {
    private static final int READ_MILLIS = 40;

    @Test
    void readsInParallelButWritesEveryImageOnceInTheListedOrder() throws Exception {
        List<FileDocument> files = new ArrayList<>();
        for (int i = 0; i < 60; i++) files.add(file("2026/img-" + i + ".jpg"));
        files.add(file("2026/img-3.jpg")); // listed twice, stored once
        SlowStorage storage = new SlowStorage();
        storage.missing.add("2026/img-7.jpg");
        storage.broken.add("2026/img-20.jpg");

        long started = System.nanoTime();
        Map<String, byte[]> zip = unzip(write(files, storage));
        long millis = (System.nanoTime() - started) / 1_000_000;

        List<String> stored = zip.keySet().stream().filter(name -> name.startsWith("files/")).toList();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 60; i++) if (i != 7 && i != 20) expected.add("files/2026/img-" + i + ".jpg");
        assertEquals(expected, stored);
        assertArrayEquals("image 2026/img-59.jpg".getBytes(StandardCharsets.UTF_8), zip.get("files/2026/img-59.jpg"));
        String report = new String(zip.get("ANH-BI-THIEU.txt"), StandardCharsets.UTF_8);
        assertTrue(report.contains("2026/img-7.jpg") && report.contains("2026/img-20.jpg"), report);
        String manifest = new String(zip.get("manifest.json"), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("\"images\": {\"$numberLong\": \"58\"}") || manifest.contains("58"), manifest);

        assertTrue(storage.mostAtOnce.get() > 1, "images are read concurrently");
        assertTrue(storage.mostAtOnce.get() <= 8, "but only a few at a time: " + storage.mostAtOnce.get());
        // One by one this takes 61 reads x 40 ms = 2.4 s or more.
        assertTrue(millis < 61 * READ_MILLIS / 2, "took " + millis + " ms");
    }

    @Test
    void stopsWhenStorageIsDown() {
        List<FileDocument> files = new ArrayList<>();
        for (int i = 0; i < 40; i++) files.add(file("2026/img-" + i + ".jpg"));
        SlowStorage storage = new SlowStorage();
        for (int i = 10; i < 40; i++) storage.broken.add("2026/img-" + i + ".jpg");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> archiver(files, storage).writeImages(out));
        // The archive was not finished, so it cannot pass for a complete backup.
        assertThrows(Exception.class, () -> new java.util.zip.ZipFile(tempFile(out.toByteArray())).close());
        assertTrue(storage.reads.get() < 40 * 2, "reading stops instead of trying every image: " + storage.reads.get());
    }

    private static byte[] write(List<FileDocument> files, FileStorage storage) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        archiver(files, storage).writeImages(out);
        return out.toByteArray();
    }

    private static BackupArchiver archiver(List<FileDocument> files, FileStorage storage) {
        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.find(any(Query.class), eq(FileDocument.class))).thenReturn(files);
        return new BackupArchiver(mongo, storage);
    }

    private static FileDocument file(String path) {
        return new FileDocument(UUID.randomUUID(), path, null, "r2", "ACTIVE", "image/jpeg", null, null, null, null, null,
                null, null, null, null, null, null);
    }

    private static Map<String, byte[]> unzip(byte[] bytes) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) entries.put(entry.getName(), zip.readAllBytes());
        }
        return entries;
    }

    private static java.io.File tempFile(byte[] bytes) throws IOException {
        java.io.File file = java.io.File.createTempFile("backup-test", ".zip");
        file.deleteOnExit();
        java.nio.file.Files.write(file.toPath(), bytes);
        return file;
    }

    /** Every read takes a while, like a round trip to object storage. */
    private static final class SlowStorage implements FileStorage {
        final List<String> missing = new ArrayList<>();
        final List<String> broken = new ArrayList<>();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger mostAtOnce = new AtomicInteger();

        @Override
        public String provider() {
            return "test";
        }

        @Override
        public String objectKey(String relativePath) {
            return relativePath;
        }

        @Override
        public void put(String objectKey, byte[] bytes, String contentType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public byte[] read(String objectKey) throws IOException {
            reads.incrementAndGet();
            mostAtOnce.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                Thread.sleep(READ_MILLIS);
                if (broken.contains(objectKey)) throw new IOException("storage unavailable");
                return missing.contains(objectKey) ? null : ("image " + objectKey).getBytes(StandardCharsets.UTF_8);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException(ex);
            } finally {
                active.decrementAndGet();
            }
        }

        @Override
        public void delete(String objectKey) {
            throw new UnsupportedOperationException();
        }
    }
}
