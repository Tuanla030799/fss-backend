package com.fss.backend.backup;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The few Google Drive calls a backup needs, on behalf of the shop owner's own Google account (OAuth refresh token
 * with the {@code drive.file} scope, so this app only ever sees the files and folders it created itself). A service
 * account cannot be used here: it has no storage quota in a personal Drive.
 *
 * <p>Every failure is a {@link DriveException} whose message is safe to log: it never holds the client secret, the
 * refresh token or an access token.
 */
@Component
class DriveClient {
    static final String FOLDER_TYPE = "application/vnd.google-apps.folder";
    /** Resumable uploads take chunks in multiples of 256 KiB; this is also the most that is held in memory. */
    static final int CHUNK_BYTES = 8 * 1024 * 1024;
    private static final int MAX_CHUNK_ATTEMPTS = 4;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration CHUNK_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration TOKEN_MARGIN = Duration.ofMinutes(1);
    private static final int MAX_ERROR_LENGTH = 300;
    private static final Pattern COMMITTED_RANGE = Pattern.compile("bytes=0-(\\d+)");

    record DriveFile(String id, String name, long sizeBytes) {}

    static class DriveException extends RuntimeException {
        private final boolean authorizationLost;

        DriveException(String message, boolean authorizationLost) {
            super(message);
            this.authorizationLost = authorizationLost;
        }

        DriveException(String message) {
            this(message, false);
        }

        /** Google no longer accepts the stored refresh token: the owner has to authorize again. */
        boolean authorizationLost() {
            return authorizationLost;
        }
    }

    private record AccessToken(String value, Instant refreshAt) {}

    private final ObjectMapper json;
    private final String clientId;
    private final String clientSecret;
    private final String refreshToken;
    private final String tokenUrl;
    private final String apiBaseUrl;
    private final String uploadBaseUrl;
    private final Duration retryDelay;
    private final HttpClient http;
    private volatile AccessToken cachedToken;

    DriveClient(ObjectMapper json,
                @Value("${app.backup.drive.client-id}") String clientId,
                @Value("${app.backup.drive.client-secret}") String clientSecret,
                @Value("${app.backup.drive.refresh-token}") String refreshToken,
                @Value("${app.backup.drive.token-url}") String tokenUrl,
                @Value("${app.backup.drive.api-base-url}") String apiBaseUrl,
                @Value("${app.backup.drive.upload-base-url}") String uploadBaseUrl,
                @Value("${app.backup.drive.retry-delay}") Duration retryDelay) {
        this.json = json;
        this.clientId = clientId.trim();
        this.clientSecret = clientSecret.trim();
        this.refreshToken = refreshToken.trim();
        this.tokenUrl = tokenUrl;
        this.apiBaseUrl = apiBaseUrl;
        this.uploadBaseUrl = uploadBaseUrl;
        this.retryDelay = retryDelay;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build();
    }

    boolean configured() {
        return !clientId.isEmpty() && !clientSecret.isEmpty() && !refreshToken.isEmpty();
    }

    /** The folder with this name inside {@code parentId} ({@code root} for the top of the Drive), created when missing. */
    String ensureFolder(String name, String parentId) {
        String query = "name = '" + escape(name) + "' and mimeType = '" + FOLDER_TYPE + "' and '" + escape(parentId)
                + "' in parents and trashed = false";
        JsonNode found = api("GET", "/drive/v3/files?spaces=drive&pageSize=10&fields=files(id)&q=" + encode(query), null);
        if (found.path("files").size() > 0) return found.path("files").get(0).path("id").asText();
        JsonNode created = api("POST", "/drive/v3/files?fields=id",
                Map.of("name", name, "mimeType", FOLDER_TYPE, "parents", List.of(parentId)));
        String id = created.path("id").asText();
        if (id.isBlank()) throw new DriveException("Google Drive did not return the id of the new folder");
        return id;
    }

    /** The files (not folders) directly inside a folder. */
    List<DriveFile> list(String folderId) {
        String query = "'" + escape(folderId) + "' in parents and trashed = false and mimeType != '" + FOLDER_TYPE + "'";
        List<DriveFile> files = new ArrayList<>();
        String pageToken = null;
        do {
            JsonNode page = api("GET", "/drive/v3/files?spaces=drive&pageSize=1000&fields=nextPageToken,files(id,name,size)&q="
                    + encode(query) + (pageToken == null ? "" : "&pageToken=" + encode(pageToken)), null);
            for (JsonNode file : page.path("files")) {
                files.add(new DriveFile(file.path("id").asText(), file.path("name").asText(), file.path("size").asLong(0)));
            }
            pageToken = page.path("nextPageToken").asText(null);
        } while (pageToken != null && !pageToken.isBlank());
        return files;
    }

    /** Deletes for good (Drive's bin is skipped), so old backups stop counting against the storage quota. */
    void delete(String fileId) {
        api("DELETE", "/drive/v3/files/" + encode(fileId), null);
    }

    /**
     * Uploads a finished file in chunks. A chunk that fails is tried again from wherever Google says it got to, so a
     * short network problem does not restart a large upload.
     */
    DriveFile upload(Path source, String name, String folderId) {
        long total;
        try {
            total = Files.size(source);
        } catch (IOException ex) {
            throw new DriveException("Could not read the file to upload: " + ex.getMessage());
        }
        if (total == 0) throw new DriveException("Refusing to upload an empty file");

        String metadata = write(Map.of("name", name, "parents", List.of(folderId)));
        HttpResponse<String> session = sendAuthorized(token -> HttpRequest.newBuilder(URI.create(uploadBaseUrl
                        + "/upload/drive/v3/files?uploadType=resumable&fields=id,name,size"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("X-Upload-Content-Type", "application/zip")
                .header("X-Upload-Content-Length", Long.toString(total))
                .POST(HttpRequest.BodyPublishers.ofString(metadata))
                .build(), "Google Drive upload");
        URI location = session.headers().firstValue("Location").map(URI::create)
                .orElseThrow(() -> new DriveException("Google Drive did not open an upload session"));

        byte[] buffer = new byte[CHUNK_BYTES];
        long offset = 0;
        int failures = 0;
        try (SeekableByteChannel channel = Files.newByteChannel(source)) {
            while (true) {
                // Always read from where Google says it is: it may have kept only part of the last chunk.
                channel.position(offset);
                ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, (int) Math.min(CHUNK_BYTES, total - offset));
                while (chunk.hasRemaining() && channel.read(chunk) > 0) {
                    // keep reading until the chunk is full
                }
                ChunkResult result = putChunk(location, buffer, chunk.position(), offset, total);
                if (result.file() != null) return result.file();
                if (result.committed() >= 0) {
                    offset = result.committed();
                    failures = 0;
                    continue;
                }
                if (++failures >= MAX_CHUNK_ATTEMPTS) {
                    throw new DriveException("Google Drive upload of " + name + " failed: " + result.problem());
                }
                pause(failures);
                ChunkResult status = uploadStatus(location, total);
                if (status.file() != null) return status.file();
                if (status.committed() >= 0) offset = status.committed();
            }
        } catch (IOException ex) {
            throw new DriveException("Could not read the file to upload: " + ex.getMessage());
        }
    }

    /** {@code file}: the upload is complete. {@code committed}: bytes Google holds so far, -1 when the call failed. */
    private record ChunkResult(DriveFile file, long committed, String problem) {}

    private ChunkResult putChunk(URI location, byte[] buffer, int length, long offset, long total) {
        return chunkRequest(HttpRequest.newBuilder(location)
                .timeout(CHUNK_TIMEOUT)
                .header("Content-Range", "bytes " + offset + "-" + (offset + length - 1) + "/" + total)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(buffer, 0, length))
                .build());
    }

    private ChunkResult uploadStatus(URI location, long total) {
        return chunkRequest(HttpRequest.newBuilder(location)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Range", "bytes */" + total)
                .PUT(HttpRequest.BodyPublishers.noBody())
                .build());
    }

    private ChunkResult chunkRequest(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException ex) {
            return new ChunkResult(null, -1, "network error (" + ex.getClass().getSimpleName() + ")");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DriveException("Interrupted while uploading to Google Drive");
        }
        int status = response.statusCode();
        if (status == 200 || status == 201) {
            JsonNode file = read(response.body(), "Google Drive upload");
            return new ChunkResult(new DriveFile(file.path("id").asText(), file.path("name").asText(), file.path("size").asLong(0)), 0, null);
        }
        if (status == 308) {
            // No Range header means nothing has been kept yet.
            Matcher range = COMMITTED_RANGE.matcher(response.headers().firstValue("Range").orElse(""));
            return new ChunkResult(null, range.find() ? Long.parseLong(range.group(1)) + 1 : 0, null);
        }
        if (status == 429 || status >= 500) return new ChunkResult(null, -1, "HTTP " + status);
        // 404 = the upload session expired; other 4xx will not get better by trying again.
        throw new DriveException("Google Drive upload was refused (HTTP " + status + "): " + errorText(response.body()));
    }

    private void pause(int failures) {
        try {
            Thread.sleep(retryDelay.toMillis() * failures);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DriveException("Interrupted while uploading to Google Drive");
        }
    }

    private JsonNode api(String method, String pathAndQuery, Object body) {
        String payload = body == null ? null : write(body);
        HttpResponse<String> response = sendAuthorized(token -> {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(apiBaseUrl + pathAndQuery))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + token);
            if (payload == null) {
                request.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                request.header("Content-Type", "application/json; charset=UTF-8")
                        .method(method, HttpRequest.BodyPublishers.ofString(payload));
            }
            return request.build();
        }, "Google Drive");
        return response.body() == null || response.body().isBlank() ? json.createObjectNode() : read(response.body(), "Google Drive");
    }

    /**
     * A 401 means the access token stopped working before its expiry (the owner revoked access, for example): one more
     * try with a new token either works or shows that the authorization is gone.
     */
    private HttpResponse<String> sendAuthorized(Function<String, HttpRequest> request, String what) {
        HttpResponse<String> response = send(request.apply(accessToken()), what);
        if (response.statusCode() == 401) {
            cachedToken = null;
            response = send(request.apply(accessToken()), what);
        }
        requireSuccess(response, what);
        return response;
    }

    /** Concurrent callers may both refresh when the token expires; that is harmless and avoids waiting on a lock. */
    private String accessToken() {
        AccessToken token = cachedToken;
        if (token != null && Instant.now().isBefore(token.refreshAt())) return token.value();
        if (!configured()) throw new DriveException("Google Drive backup is not configured");

        String form = "grant_type=refresh_token&client_id=" + encode(clientId) + "&client_secret=" + encode(clientSecret)
                + "&refresh_token=" + encode(refreshToken);
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(tokenUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(), "Google token endpoint");
        if (response.statusCode() / 100 != 2) {
            String error = safeRead(response.body()).path("error").asText("");
            // invalid_grant: the refresh token was revoked or expired. invalid_client: the OAuth client is gone.
            boolean lost = error.equals("invalid_grant") || error.equals("invalid_client") || error.equals("unauthorized_client");
            throw new DriveException("Google token endpoint answered HTTP " + response.statusCode()
                    + (error.isEmpty() ? "" : " (" + error + ")"), lost);
        }
        JsonNode body = read(response.body(), "Google token endpoint");
        String value = body.path("access_token").asText();
        if (value.isBlank()) throw new DriveException("Google token endpoint returned no usable access token");
        long expiresIn = Math.max(body.path("expires_in").asLong(3600), 120);
        cachedToken = new AccessToken(value, Instant.now().plusSeconds(expiresIn).minus(TOKEN_MARGIN));
        return value;
    }

    private HttpResponse<String> send(HttpRequest request, String what) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException ex) {
            throw new DriveException(what + " could not be reached (" + ex.getClass().getSimpleName() + ")");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DriveException("Interrupted while calling " + what);
        }
    }

    private void requireSuccess(HttpResponse<String> response, String what) {
        if (response.statusCode() / 100 == 2) return;
        throw new DriveException(what + " answered HTTP " + response.statusCode() + ": " + errorText(response.body()));
    }

    /** Google's own error message, shortened; never the whole body. */
    private String errorText(String body) {
        JsonNode error = safeRead(body).path("error");
        String message = error.isObject() ? error.path("message").asText("") : error.asText("");
        if (message.isBlank()) message = "no details";
        return message.length() <= MAX_ERROR_LENGTH ? message : message.substring(0, MAX_ERROR_LENGTH) + "…";
    }

    private JsonNode safeRead(String body) {
        try {
            return body == null || body.isBlank() ? json.createObjectNode() : json.readTree(body);
        } catch (JsonProcessingException ex) {
            return json.createObjectNode();
        }
    }

    private JsonNode read(String body, String what) {
        try {
            return json.readTree(body);
        } catch (JsonProcessingException ex) {
            throw new DriveException(what + " returned a response that is not JSON");
        }
    }

    private String write(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw new DriveException("Could not build the request for Google Drive");
        }
    }

    /** For values inside a Drive search query. */
    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
