package com.fss.backend.backup;

import com.fss.backend.file.FileDocument;
import com.fss.backend.file.FileStatus;
import com.fss.backend.file.FileStorage;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Streams backups as ZIP files; nothing is written to disk and only one document or a handful of images is held in
 * memory.
 *
 * <ul>
 *   <li>Database: the directory layout of {@code mongodump} ({@code dump/<db>/<collection>.bson} and
 *       {@code .metadata.json} with the indexes), so {@code mongorestore} restores the exact BSON.</li>
 *   <li>Images: {@code files/<path>}, the same keys as in R2.</li>
 * </ul>
 *
 * Both start with a guide (which also gets the first byte out before Heroku's 30 s limit) and end with
 * {@code manifest.json}. When something fails, the ZIP is deliberately left without its central directory so a
 * partial file can never be mistaken for a good backup.
 */
@Component
class BackupArchiver {
    private static final Logger log = LoggerFactory.getLogger(BackupArchiver.class);
    /** Sessions are credentials and useless after a restore: admins simply log in again. */
    static final Set<String> EXCLUDED_COLLECTIONS = Set.of("refresh_tokens");
    /** This many unreadable images in a row means the storage is down, not that a few objects are broken. */
    private static final int MAX_CONSECUTIVE_FAILURES = 5;
    /** Images fetched from storage at the same time, and the most that are held in memory. */
    private static final int IMAGE_READERS = 8;
    private static final JsonWriterSettings EXTENDED_JSON = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build();

    private final MongoTemplate mongo;
    private final FileStorage storage;
    private final ZoneId zone;

    BackupArchiver(MongoTemplate mongo, FileStorage storage, @Value("${app.time-zone:Asia/Ho_Chi_Minh}") String timeZone) {
        this.mongo = mongo;
        this.storage = storage;
        this.zone = ZoneId.of(timeZone);
    }

    List<String> collections() {
        List<String> names = new ArrayList<>();
        for (Document info : mongo.getDb().listCollections()) {
            String name = info.getString("name");
            boolean isCollection = "collection".equals(info.getString("type"));
            if (isCollection && !name.startsWith("system.") && !EXCLUDED_COLLECTIONS.contains(name)) names.add(name);
        }
        names.sort(null);
        return names;
    }

    /** Files that belong to the shop; uploads in progress and files being deleted are left out. */
    static Criteria storedFiles() {
        return Criteria.where("status").in(FileStatus.ACTIVE, FileStatus.INACTIVE);
    }

    void writeDatabase(OutputStream target) throws IOException {
        MongoDatabase db = mongo.getDb();
        // Not try-with-resources: closing would finish the ZIP even after a failure.
        ZipOutputStream zip = new ZipOutputStream(new ClientOutput(target), StandardCharsets.UTF_8);
        text(zip, "HUONG-DAN-KHOI-PHUC.txt", BackupGuides.database(db.getName()));
        zip.flush();

        BsonDocument counts = new BsonDocument();
        for (String name : collections()) {
            counts.append(name, new BsonInt64(collection(zip, db, name)));
        }
        manifest(zip, new BsonDocument("type", new BsonString("database"))
                .append("database", new BsonString(db.getName()))
                .append("documents", counts));
        zip.finish();
        zip.flush();
    }

    private long collection(ZipOutputStream zip, MongoDatabase db, String name) throws IOException {
        MongoCollection<RawBsonDocument> source = db.getCollection(name, RawBsonDocument.class);
        String prefix = "dump/" + db.getName() + "/" + name;

        BsonArray indexes = new BsonArray();
        source.listIndexes(BsonDocument.class).forEach(indexes::add);
        text(zip, prefix + ".metadata.json", new BsonDocument("indexes", indexes)
                .append("collectionName", new BsonString(name))
                .append("type", new BsonString("collection"))
                .toJson(EXTENDED_JSON));

        long count = 0;
        zip.putNextEntry(new ZipEntry(prefix + ".bson"));
        try (MongoCursor<RawBsonDocument> cursor = source.find().iterator()) {
            while (cursor.hasNext()) {
                ByteBuffer bytes = cursor.next().getByteBuffer().asNIO();
                zip.write(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining());
                count++;
            }
        }
        zip.closeEntry();
        return count;
    }

    /** Every stored image once, in a stable order; only those of {@code month} ({@code yyyy-MM}) when it is given. */
    List<FileDocument> imageFiles(String month) {
        Query query = Query.query(storedFiles()).with(Sort.by("path"));
        query.fields().include("path").include("objectKey").include("sizeBytes").include("createdAt");
        Set<String> seen = new HashSet<>();
        return mongo.find(query, FileDocument.class).stream()
                .filter(file -> file.path() != null && seen.add(file.path()))
                .filter(file -> month == null || month.equals(ImageMonth.of(file, zone)))
                .toList();
    }

    /** The months that have images, newest first, with what a backup of each one holds. */
    List<BackupDtos.ImageMonthSummary> imageMonths() {
        Map<String, long[]> totals = new TreeMap<>(Comparator.reverseOrder());
        for (FileDocument file : imageFiles(null)) {
            String month = ImageMonth.of(file, zone);
            if (month == null) continue;
            long[] total = totals.computeIfAbsent(month, key -> new long[2]);
            total[0]++;
            total[1] += file.sizeBytes() == null ? 0 : file.sizeBytes();
        }
        return totals.entrySet().stream()
                .map(entry -> new BackupDtos.ImageMonthSummary(entry.getKey(), entry.getValue()[0], entry.getValue()[1]))
                .toList();
    }

    /** {@code month} is {@code yyyy-MM}, or {@code null} for every image. */
    void writeImages(OutputStream target, String month) throws IOException {
        ZipOutputStream zip = new ZipOutputStream(new ClientOutput(target), StandardCharsets.UTF_8);
        text(zip, "HUONG-DAN-KHOI-PHUC.txt", BackupGuides.images(month));
        zip.flush();

        List<FileDocument> files = imageFiles(month);

        List<String> missing = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        long images = 0;
        long totalBytes = 0;
        int consecutiveFailures = 0;
        // One storage round trip per image is what takes the time, so several run at once. They are still written
        // in the listed order, and at most IMAGE_READERS images wait in memory.
        ExecutorService readers = Executors.newFixedThreadPool(IMAGE_READERS, runnable -> {
            Thread thread = new Thread(runnable, "backup-image-reader");
            thread.setDaemon(true);
            return thread;
        });
        ArrayDeque<PendingImage> pending = new ArrayDeque<>();
        try {
            Iterator<FileDocument> remaining = files.iterator();
            while (true) {
                while (pending.size() < IMAGE_READERS && remaining.hasNext()) {
                    FileDocument file = remaining.next();
                    pending.addLast(new PendingImage(file.path(), readers.submit(() -> read(file))));
                }
                PendingImage next = pending.pollFirst();
                if (next == null) break;
                byte[] bytes;
                try {
                    bytes = next.bytes();
                    consecutiveFailures = 0;
                } catch (IOException ex) {
                    log.warn("Backup could not read image path={}: {}", next.path(), ex.getMessage());
                    failed.add(next.path());
                    if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) throw ex;
                    continue;
                }
                if (bytes == null) {
                    missing.add(next.path());
                    continue;
                }
                stored(zip, "files/" + next.path(), bytes);
                images++;
                totalBytes += bytes.length;
            }
        } finally {
            // Also after a failure or a cancelled download: nothing keeps reading from storage.
            for (PendingImage image : pending) image.result().cancel(true);
            readers.shutdownNow();
        }

        if (!missing.isEmpty() || !failed.isEmpty()) {
            text(zip, "ANH-BI-THIEU.txt", BackupGuides.missingImages(missing, failed));
        }
        BsonDocument manifest = new BsonDocument("type", new BsonString("images"));
        if (month != null) manifest.append("month", new BsonString(month));
        manifest(zip, manifest
                .append("images", new BsonInt64(images))
                .append("bytes", new BsonInt64(totalBytes))
                .append("missing", new BsonInt64(missing.size()))
                .append("failed", new BsonInt64(failed.size())));
        zip.finish();
        zip.flush();
        log.info("Image backup written month={} images={} bytes={} missing={} failed={}", month == null ? "all" : month, images, totalBytes,
                missing.size(), failed.size());
    }

    private record PendingImage(String path, Future<byte[]> result) {
        byte[] bytes() throws IOException {
            try {
                return result.get();
            } catch (ExecutionException ex) {
                if (ex.getCause() instanceof IOException io) throw io;
                throw new IOException("Image read failed: " + ex.getCause(), ex.getCause());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while reading images", ex);
            }
        }
    }

    private byte[] read(FileDocument file) throws IOException {
        String key = file.objectKey() != null ? file.objectKey() : storage.objectKey(file.path());
        try {
            return storage.read(key);
        } catch (IOException first) {
            return storage.read(key);
        }
    }

    /** Images are already compressed, so they are stored as is (this needs size and CRC up front). */
    private static void stored(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void text(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static void manifest(ZipOutputStream zip, BsonDocument content) throws IOException {
        text(zip, "manifest.json", content.append("completedAt", new BsonString(Instant.now().toString()))
                .toJson(JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).indent(true).build()));
    }

    /** Tells a lost client apart from storage and database errors. */
    private static final class ClientOutput extends FilterOutputStream {
        ClientOutput(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            try {
                out.write(b);
            } catch (IOException ex) {
                throw new ClientGoneException(ex);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
            } catch (IOException ex) {
                throw new ClientGoneException(ex);
            }
        }

        @Override
        public void flush() throws IOException {
            try {
                out.flush();
            } catch (IOException ex) {
                throw new ClientGoneException(ex);
            }
        }
    }
}
