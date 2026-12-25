package com.fss.backend.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A local stand-in for the parts of Google's OAuth token endpoint and Drive API that backups use: folders, listing,
 * deleting and resumable uploads. It checks what a real Drive would reject (the access token, chunk positions).
 */
public final class FakeDrive implements AutoCloseable {
    public static final String FOLDER_TYPE = "application/vnd.google-apps.folder";
    public static final String ACCESS_TOKEN = "fake-access-token";
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");
    private static final Pattern STATUS = Pattern.compile("bytes \\*/(\\d+)");
    private static final Pattern PARENT = Pattern.compile("'([^']+)' in parents");
    private static final Pattern NAME = Pattern.compile("name = '((?:[^'\\\\]|\\\\.)*)'");

    public record Entry(String id, String name, String mimeType, String parent, byte[] bytes) {
        public boolean folder() {
            return FOLDER_TYPE.equals(mimeType);
        }
    }

    private static final class Session {
        final String name;
        final String parent;
        final ByteArrayOutputStream received = new ByteArrayOutputStream();

        Session(String name, String parent) {
            this.name = name;
            this.parent = parent;
        }
    }

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();
    /** Form bodies sent to the token endpoint. */
    public final List<String> tokenRequests = new ArrayList<>();
    /** {@code Content-Range} of every chunk request, in order. */
    public final List<String> chunkRanges = new ArrayList<>();
    /** When set, the token endpoint refuses with this OAuth error (e.g. {@code invalid_grant}). */
    public volatile String tokenError;
    /** This many chunk requests are answered with HTTP 503 before the upload works again. */
    public final AtomicInteger failChunks = new AtomicInteger();
    /** The next chunk is only half kept, as when a connection drops mid-request. */
    public volatile boolean keepHalfOfNextChunk;

    public FakeDrive() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        server.createContext("/token", this::token);
        server.createContext("/drive/v3/files", this::files);
        server.createContext("/upload/drive/v3/files", this::openSession);
        server.createContext("/upload/session/", this::chunk);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    /** Files (not folders) in the folder reached by these folder names from the top of the Drive. */
    public synchronized List<Entry> filesIn(String... folderPath) {
        String parent = "root";
        for (String name : folderPath) {
            String current = parent;
            parent = entries.values().stream()
                    .filter(entry -> entry.folder() && entry.name().equals(name) && entry.parent().equals(current))
                    .map(Entry::id).findFirst().orElse(null);
            if (parent == null) return List.of();
        }
        String folder = parent;
        return entries.values().stream().filter(entry -> !entry.folder() && entry.parent().equals(folder)).toList();
    }

    public synchronized void reset() {
        entries.clear();
        sessions.clear();
        tokenRequests.clear();
        chunkRanges.clear();
        tokenError = null;
        failChunks.set(0);
        keepHalfOfNextChunk = false;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private synchronized void token(HttpExchange exchange) throws IOException {
        tokenRequests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        if (tokenError != null) {
            respond(exchange, 400, Map.of("error", tokenError, "error_description", "Token has been expired or revoked."));
            return;
        }
        respond(exchange, 200, Map.of("access_token", ACCESS_TOKEN, "expires_in", 3600, "token_type", "Bearer"));
    }

    private synchronized void files(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        switch (exchange.getRequestMethod()) {
            case "GET" -> {
                String query = param(exchange, "q");
                Matcher parent = PARENT.matcher(query);
                Matcher name = NAME.matcher(query);
                String wantedParent = parent.find() ? parent.group(1) : null;
                String wantedName = name.find() ? name.group(1).replace("\\'", "'").replace("\\\\", "\\") : null;
                boolean foldersOnly = query.contains("mimeType = '" + FOLDER_TYPE + "'");
                boolean filesOnly = query.contains("mimeType != '" + FOLDER_TYPE + "'");
                List<Map<String, Object>> found = new ArrayList<>();
                for (Entry entry : entries.values()) {
                    if (wantedParent != null && !entry.parent().equals(wantedParent)) continue;
                    if (wantedName != null && !entry.name().equals(wantedName)) continue;
                    if ((foldersOnly && !entry.folder()) || (filesOnly && entry.folder())) continue;
                    found.add(describe(entry));
                }
                respond(exchange, 200, Map.of("files", found));
            }
            case "POST" -> {
                JsonNode body = json.readTree(exchange.getRequestBody());
                Entry folder = new Entry("id-" + ids.incrementAndGet(), body.path("name").asText(), body.path("mimeType").asText(),
                        body.path("parents").path(0).asText("root"), new byte[0]);
                entries.put(folder.id(), folder);
                respond(exchange, 200, describe(folder));
            }
            case "DELETE" -> {
                boolean removed = entries.remove(path.substring(path.lastIndexOf('/') + 1)) != null;
                if (removed) {
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                } else {
                    respond(exchange, 404, Map.of("error", Map.of("message", "File not found")));
                }
            }
            default -> respond(exchange, 405, Map.of());
        }
    }

    private synchronized void openSession(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) return;
        JsonNode body = json.readTree(exchange.getRequestBody());
        String id = "session-" + ids.incrementAndGet();
        sessions.put(id, new Session(body.path("name").asText(), body.path("parents").path(0).asText("root")));
        exchange.getResponseHeaders().add("Location", baseUrl() + "/upload/session/" + id);
        respond(exchange, 200, Map.of());
    }

    private synchronized void chunk(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        Session session = sessions.get(path.substring(path.lastIndexOf('/') + 1));
        byte[] body = exchange.getRequestBody().readAllBytes();
        String range = exchange.getRequestHeaders().getFirst("Content-Range");
        chunkRanges.add(range);
        if (session == null) {
            respond(exchange, 404, Map.of("error", Map.of("message", "Upload session not found")));
            return;
        }
        if (failChunks.get() > 0 && failChunks.getAndDecrement() > 0) {
            respond(exchange, 503, Map.of("error", Map.of("message", "Backend Error")));
            return;
        }
        long total;
        Matcher data = RANGE.matcher(range == null ? "" : range);
        Matcher status = STATUS.matcher(range == null ? "" : range);
        if (data.matches()) {
            long start = Long.parseLong(data.group(1));
            long end = Long.parseLong(data.group(2));
            total = Long.parseLong(data.group(3));
            if (start != session.received.size() || end - start + 1 != body.length) {
                respond(exchange, 400, Map.of("error", Map.of("message", "Invalid chunk position " + range)));
                return;
            }
            boolean last = end + 1 == total;
            if (!last && body.length % (256 * 1024) != 0) {
                respond(exchange, 400, Map.of("error", Map.of("message", "Chunk size must be a multiple of 256 KiB")));
                return;
            }
            if (keepHalfOfNextChunk) {
                keepHalfOfNextChunk = false;
                session.received.write(body, 0, body.length / 2);
                respond(exchange, 503, Map.of("error", Map.of("message", "Backend Error")));
                return;
            }
            session.received.write(body);
        } else if (status.matches()) {
            total = Long.parseLong(status.group(1));
        } else {
            respond(exchange, 400, Map.of("error", Map.of("message", "Missing Content-Range")));
            return;
        }
        if (session.received.size() == total) {
            Entry file = new Entry("id-" + ids.incrementAndGet(), session.name, "application/zip", session.parent, session.received.toByteArray());
            entries.put(file.id(), file);
            sessions.values().remove(session);
            respond(exchange, 200, describe(file));
            return;
        }
        if (session.received.size() > 0) exchange.getResponseHeaders().add("Range", "bytes=0-" + (session.received.size() - 1));
        exchange.sendResponseHeaders(308, -1);
        exchange.close();
    }

    private boolean authorized(HttpExchange exchange) throws IOException {
        // Revoking the grant also ends the access tokens that were issued from it.
        boolean valid = tokenError == null && ("Bearer " + ACCESS_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"));
        if (valid) return true;
        respond(exchange, 401, Map.of("error", Map.of("message", "Invalid Credentials")));
        return false;
    }

    private static Map<String, Object> describe(Entry entry) {
        Map<String, Object> described = new LinkedHashMap<>();
        described.put("id", entry.id());
        described.put("name", entry.name());
        // Drive reports sizes as strings.
        if (!entry.folder()) described.put("size", Long.toString(entry.bytes().length));
        return described;
    }

    private static String param(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return "";
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                return URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
