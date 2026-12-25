package com.fss.backend.file;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One-off move of the files uploaded before the folders were split by month: {@code yyyy-MM-dd/<uuid>-name} becomes
 * {@code yyyy/MM/dd/<uuid>-name}, the layout of new uploads.
 *
 * <ol>
 *   <li>Each stored object is copied to its new key. The old object is kept, so pages cached anywhere and links
 *       outside the shop keep working.</li>
 *   <li>The {@code files} document gets the new {@code path} and {@code objectKey}; the old ones stay in
 *       {@code legacyPath} and {@code legacyObjectKey}, which is what {@link Mode#REVERT} goes back to.</li>
 *   <li>Every other collection is searched for the old path of a moved file, in any string of any document (HTML,
 *       {@code htmlFilePaths}, copied image paths), and those strings are rewritten.</li>
 * </ol>
 *
 * Running it again is safe: files already moved are skipped and the rewrite also covers files moved by an earlier,
 * interrupted run. A file whose object cannot be read is left exactly as it is and listed in the report.
 */
@Service
public class ImageFolderMigration {
    private static final Logger log = LoggerFactory.getLogger(ImageFolderMigration.class);
    private static final String UUID_TEXT = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    /** A stored path in the old layout. Group 4 is the unique part of the file name, the rest of the name follows. */
    private static final Pattern OLD_PATH = Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})/(" + UUID_TEXT + ")-.+");
    /** The same two layouts wherever they occur inside a longer string, such as an image URL in HTML. */
    private static final Pattern OLD_IN_TEXT = Pattern.compile("(?<![\\w-])(\\d{4})-(\\d{2})-(\\d{2})/(" + UUID_TEXT + ")(?=-)");
    private static final Pattern NEW_IN_TEXT = Pattern.compile("(?<![\\w-])(\\d{4})/(\\d{2})/(\\d{2})/(" + UUID_TEXT + ")(?=-)");
    private static final int COPY_THREADS = 6;
    private static final int LISTED_PROBLEMS = 30;

    public enum Mode {
        /** Reads everything, including every stored object, and changes nothing. */
        DRY_RUN,
        APPLY,
        /** Puts back the paths of files moved by {@link #APPLY}; the copies made in the new folders stay. */
        REVERT;

        public static Mode of(String text) {
            return valueOf(text.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        }
    }

    /**
     * {@code files}: documents in the layout this run starts from. {@code moved}: files whose path was (or, in a dry
     * run, would be) changed. {@code rewritten}: documents per collection whose text was (or would be) rewritten.
     * {@code leftovers}: per collection, strings that still name the starting layout afterwards, for files that were
     * not moved. {@code problems}: why a file was skipped, capped.
     */
    public record Report(Mode mode, int files, int moved, int skipped, long bytes, Map<String, Integer> rewritten,
                         Map<String, Integer> leftovers, List<String> problems) {}

    private final MongoTemplate mongo;
    private final FileStorage storage;

    ImageFolderMigration(MongoTemplate mongo, FileStorage storage) {
        this.mongo = mongo;
        this.storage = storage;
    }

    public Report run(Mode mode) {
        return mode == Mode.REVERT ? revert() : move(mode == Mode.APPLY);
    }

    private record Candidate(Object id, String oldPath, String newPath, String oldKey, String contentType, String text) {}

    private Report move(boolean apply) {
        MongoCollection<Document> files = mongo.getCollection(FileDocument.COLLECTION);
        List<String> problems = Collections.synchronizedList(new ArrayList<>());
        List<Candidate> candidates = new ArrayList<>();
        int found = 0;
        for (Document file : files.find(Filters.regex("path", "^\\d{4}-\\d{2}-\\d{2}/"))) {
            found++;
            String path = file.getString("path");
            Matcher old = OLD_PATH.matcher(path);
            if (!old.matches()) {
                problems.add("unexpected file name, left alone: " + path);
            } else if (FileStatus.UPLOADING.equals(file.getString("status")) || FileStatus.DELETING.equals(file.getString("status"))) {
                // The upload or the clean-up job is working on these right now; they are gone or settled within a day.
                problems.add("being " + (FileStatus.UPLOADING.equals(file.getString("status")) ? "uploaded" : "deleted")
                        + ", left alone: " + path);
            } else if (!storage.provider().equals(file.getString("storageProvider"))) {
                problems.add("kept by another storage (" + file.getString("storageProvider") + "), left alone: " + path);
            } else {
                String newPath = old.group(1) + "/" + old.group(2) + "/" + old.group(3) + "/" + path.substring(11);
                String text = old.group(1) + "-" + old.group(2) + "-" + old.group(3) + "/" + old.group(4);
                candidates.add(new Candidate(file.get("_id"), path, newPath, file.getString("objectKey"),
                        file.getString("contentType"), text.toLowerCase(Locale.ROOT)));
            }
        }
        log.info("Image folder migration {}: {} files in the old layout, {} can be moved", apply ? "APPLY" : "DRY RUN",
                found, candidates.size());

        AtomicLong bytes = new AtomicLong();
        List<Candidate> copied = copy(candidates, apply, bytes, problems);

        int moved = 0;
        Map<String, String> renames = new HashMap<>();
        for (Candidate file : copied) {
            if (apply) {
                // Only while the document still has the path this run read: a second run or an edit in between wins.
                long changed = files.updateOne(Filters.and(Filters.eq("_id", file.id()), Filters.eq("path", file.oldPath())),
                        new Document("$set", new Document("path", file.newPath())
                                .append("objectKey", storage.objectKey(file.newPath()))
                                .append("legacyPath", file.oldPath())
                                .append("legacyObjectKey", file.oldKey()))).getModifiedCount();
                if (changed == 0) {
                    problems.add("changed by someone else during the run, left alone: " + file.oldPath());
                    continue;
                }
            }
            moved++;
            renames.put(file.text(), toNewLayout(file.text()));
        }
        // Files moved by an earlier run that stopped before the texts were rewritten.
        for (Document file : files.find(Filters.exists("legacyPath"))) {
            Matcher old = OLD_PATH.matcher(String.valueOf(file.get("legacyPath")));
            if (old.matches()) {
                String text = (old.group(1) + "-" + old.group(2) + "-" + old.group(3) + "/" + old.group(4)).toLowerCase(Locale.ROOT);
                renames.putIfAbsent(text, toNewLayout(text));
            }
        }

        Map<String, Integer> leftovers = new TreeMap<>();
        Map<String, Integer> rewritten = rewriteTexts(OLD_IN_TEXT, renames, apply, leftovers, problems);
        return report(apply ? Mode.APPLY : Mode.DRY_RUN, found, moved, found - moved, bytes.get(), rewritten, leftovers, problems);
    }

    /** Copies (or, in a dry run, only reads) every object and returns the files whose object is in place. */
    private List<Candidate> copy(List<Candidate> candidates, boolean apply, AtomicLong bytes, List<String> problems) {
        ExecutorService pool = Executors.newFixedThreadPool(COPY_THREADS, task -> {
            Thread thread = new Thread(task, "image-folder-migration");
            thread.setDaemon(true);
            return thread;
        });
        AtomicInteger done = new AtomicInteger();
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (Candidate file : candidates) {
                results.add(pool.submit(() -> {
                    try {
                        byte[] content = storage.read(file.oldKey());
                        if (content == null) {
                            problems.add("stored object is missing, left alone: " + file.oldPath());
                            return false;
                        }
                        if (apply) storage.put(storage.objectKey(file.newPath()), content, file.contentType());
                        bytes.addAndGet(content.length);
                        return true;
                    } catch (IOException | RuntimeException ex) {
                        problems.add("could not be copied (" + ex.getMessage() + "), left alone: " + file.oldPath());
                        return false;
                    } finally {
                        int count = done.incrementAndGet();
                        if (count % 200 == 0) log.info("Image folder migration: {} of {} objects", count, candidates.size());
                    }
                }));
            }
            List<Candidate> copied = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                if (results.get(i).get()) copied.add(candidates.get(i));
            }
            return copied;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while copying objects", ex);
        } catch (java.util.concurrent.ExecutionException ex) {
            throw new IllegalStateException("Copying objects failed", ex.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    private Report revert() {
        MongoCollection<Document> files = mongo.getCollection(FileDocument.COLLECTION);
        List<String> problems = new ArrayList<>();
        Map<String, String> renames = new HashMap<>();
        int found = 0;
        int moved = 0;
        for (Document file : files.find(Filters.exists("legacyPath"))) {
            found++;
            String legacyPath = String.valueOf(file.get("legacyPath"));
            String legacyKey = file.getString("legacyObjectKey");
            Matcher old = OLD_PATH.matcher(legacyPath);
            try {
                if (!old.matches() || legacyKey == null || storage.read(legacyKey) == null) {
                    problems.add("the old object is gone, kept in the new folder: " + file.getString("path"));
                    continue;
                }
            } catch (IOException | RuntimeException ex) {
                problems.add("could not be checked (" + ex.getMessage() + "), kept in the new folder: " + file.getString("path"));
                continue;
            }
            files.updateOne(Filters.eq("_id", file.get("_id")), new Document("$set", new Document("path", legacyPath)
                    .append("objectKey", legacyKey)).append("$unset", new Document("legacyPath", "").append("legacyObjectKey", "")));
            moved++;
            String text = (old.group(1) + "-" + old.group(2) + "-" + old.group(3) + "/" + old.group(4)).toLowerCase(Locale.ROOT);
            renames.put(toNewLayout(text), text);
        }
        Map<String, Integer> leftovers = new TreeMap<>();
        Map<String, Integer> rewritten = rewriteTexts(NEW_IN_TEXT, renames, true, leftovers, problems);
        // Texts in the new layout that belong to files uploaded there in the first place are expected, not leftovers.
        return report(Mode.REVERT, found, moved, found - moved, 0, rewritten, Map.of(), problems);
    }

    /** {@code 2026-10-14/<uuid>} to {@code 2026/10/14/<uuid>}. */
    private static String toNewLayout(String text) {
        return text.substring(0, 4) + "/" + text.substring(5, 7) + "/" + text.substring(8);
    }

    /**
     * Rewrites, in every collection but {@code files}, each string that names one of {@code renames}. Returns the
     * number of documents changed per collection and fills {@code leftovers} with the strings that match the layout
     * but belong to no renamed file.
     */
    private Map<String, Integer> rewriteTexts(Pattern layout, Map<String, String> renames, boolean apply,
                                              Map<String, Integer> leftovers, List<String> problems) {
        Map<String, Integer> rewritten = new TreeMap<>();
        for (String name : new java.util.TreeSet<>(mongo.getCollectionNames())) {
            if (name.equals(FileDocument.COLLECTION) || name.startsWith("system.")) continue;
            MongoCollection<Document> collection = mongo.getCollection(name);
            int changedDocuments = 0;
            int[] unmatched = {0};
            for (Document document : collection.find()) {
                Document changes = new Document();
                // The fields are only written while they still hold what was read, so an edit saved by an admin in
                // between is never overwritten.
                List<org.bson.conversions.Bson> unchanged = new ArrayList<>();
                unchanged.add(Filters.eq("_id", document.get("_id")));
                for (Map.Entry<String, Object> field : document.entrySet()) {
                    if (field.getKey().equals("_id")) continue;
                    boolean[] changed = {false};
                    Object value = rewrite(field.getValue(), layout, renames, changed, unmatched);
                    if (changed[0]) {
                        changes.append(field.getKey(), value);
                        unchanged.add(Filters.eq(field.getKey(), field.getValue()));
                    }
                }
                if (changes.isEmpty()) continue;
                if (apply && collection.updateOne(Filters.and(unchanged), new Document("$set", changes)).getMatchedCount() == 0) {
                    problems.add("edited during the run, run again to finish: " + name + " " + document.get("_id"));
                    continue;
                }
                changedDocuments++;
            }
            if (changedDocuments > 0) rewritten.put(name, changedDocuments);
            if (unmatched[0] > 0) leftovers.put(name, unmatched[0]);
        }
        return rewritten;
    }

    private static Object rewrite(Object value, Pattern layout, Map<String, String> renames, boolean[] changed, int[] unmatched) {
        if (value instanceof String text) {
            Matcher match = layout.matcher(text);
            if (!match.find()) return text;
            StringBuilder result = new StringBuilder(text.length() + 8);
            do {
                String replacement = renames.get(match.group().toLowerCase(Locale.ROOT));
                if (replacement == null) {
                    unmatched[0]++;
                    match.appendReplacement(result, Matcher.quoteReplacement(match.group()));
                } else {
                    changed[0] = true;
                    // The date folders are rewritten; the unique name keeps the letter case it has in the text.
                    match.appendReplacement(result, Matcher.quoteReplacement(replacement.substring(0, 11) + match.group(4)));
                }
            } while (match.find());
            match.appendTail(result);
            return result.toString();
        }
        if (value instanceof Document document) {
            Document copy = new Document();
            document.forEach((key, nested) -> copy.append(key, rewrite(nested, layout, renames, changed, unmatched)));
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object nested : list) copy.add(rewrite(nested, layout, renames, changed, unmatched));
            return copy;
        }
        return value;
    }

    private static Report report(Mode mode, int files, int moved, int skipped, long bytes, Map<String, Integer> rewritten,
                                 Map<String, Integer> leftovers, List<String> problems) {
        List<String> listed = new ArrayList<>(problems.subList(0, Math.min(LISTED_PROBLEMS, problems.size())));
        if (problems.size() > LISTED_PROBLEMS) listed.add("... and " + (problems.size() - LISTED_PROBLEMS) + " more");
        Report report = new Report(mode, files, moved, skipped, bytes, rewritten, leftovers, listed);
        log.info("Image folder migration {} finished: files={} moved={} skipped={} bytes={} rewritten={} leftovers={}",
                mode, files, moved, skipped, bytes, rewritten, leftovers);
        listed.forEach(problem -> log.warn("Image folder migration: {}", problem));
        return report;
    }
}
