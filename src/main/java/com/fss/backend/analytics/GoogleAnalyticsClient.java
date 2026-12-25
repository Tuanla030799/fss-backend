package com.fss.backend.analytics;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Minimal client of the GA4 Data API ({@code properties.batchRunReports}) signed in as a service account. Written on the
 * JDK HTTP client because the Google client libraries (gRPC, protobuf) are too heavy for the 512 MB dyno.
 *
 * <p>Every failure is a {@link GoogleAnalyticsException} whose message is safe to log: it never holds the private key,
 * the signed assertion or the access token.
 */
@Component
public class GoogleAnalyticsClient {
    private static final String SCOPE = "https://www.googleapis.com/auth/analytics.readonly";
    /** Fixed by Google, also when the token URL is overridden in tests. */
    private static final String AUDIENCE = "https://oauth2.googleapis.com/token";
    private static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration TOKEN_MARGIN = Duration.ofMinutes(1);
    private static final int MAX_ERROR_LENGTH = 300;

    private final ObjectMapper json;
    private final String propertyId;
    private final String serviceAccountJson;
    private final String dataApiBaseUrl;
    private final String tokenUrl;
    private final Duration requestTimeout;
    /** Null when not configured: no network call is possible then. */
    private final HttpClient http;

    private volatile AccessToken cachedToken;

    public GoogleAnalyticsClient(ObjectMapper json,
                                 @Value("${app.analytics.ga4.property-id}") String propertyId,
                                 @Value("${app.analytics.ga4.service-account-json}") String serviceAccountJson,
                                 @Value("${app.analytics.ga4.data-api-base-url}") String dataApiBaseUrl,
                                 @Value("${app.analytics.ga4.token-url}") String tokenUrl,
                                 @Value("${app.analytics.ga4.request-timeout}") Duration requestTimeout) {
        this.json = json;
        this.propertyId = propertyId.trim();
        this.serviceAccountJson = serviceAccountJson.trim();
        this.dataApiBaseUrl = dataApiBaseUrl;
        this.tokenUrl = tokenUrl;
        this.requestTimeout = requestTimeout;
        this.http = isConfigured()
                ? HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build()
                : null;
    }

    public static class GoogleAnalyticsException extends RuntimeException {
        GoogleAnalyticsException(String message) {
            super(message);
        }
    }

    /** One report row: the value of the dimension ("" when the report has none) and the metrics in request order. */
    public record Row(String dimension, List<Long> metrics) {}

    private record AccessToken(String value, Instant refreshAt) {}

    private record Credentials(String clientEmail, String keyId, PrivateKey privateKey) {}

    /** Wrong (as opposed to missing) settings are only reported when the figures are requested: they must not stop the boot. */
    public final boolean isConfigured() {
        return !propertyId.isEmpty() && !serviceAccountJson.isEmpty();
    }

    /** Runs up to 5 {@code RunReportRequest}s in one call. Each result holds only the rows with data. */
    public List<List<Row>> batchRunReports(List<Map<String, Object>> requests) {
        if (!propertyId.matches("\\d+")) {
            throw new GoogleAnalyticsException("GA4_PROPERTY_ID must be the numeric property id, not a G-... measurement id");
        }
        HttpRequest request = HttpRequest
                .newBuilder(URI.create(dataApiBaseUrl + "/v1beta/properties/" + propertyId + ":batchRunReports"))
                .header("Authorization", "Bearer " + accessToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(write(Map.of("requests", requests))))
                .build();
        JsonNode reports;
        try {
            reports = send(request, "GA4 Data API").path("reports");
        } catch (GoogleAnalyticsException ex) {
            // The token may have been revoked before its expiry: the next request signs in again.
            cachedToken = null;
            throw ex;
        }
        if (reports.size() != requests.size()) {
            throw new GoogleAnalyticsException("GA4 Data API returned " + reports.size() + " reports instead of " + requests.size());
        }
        List<List<Row>> result = new ArrayList<>();
        reports.forEach(report -> result.add(rows(report)));
        return result;
    }

    private static List<Row> rows(JsonNode report) {
        List<Row> rows = new ArrayList<>();
        // "rows" is left out when the period has no data.
        for (JsonNode row : report.path("rows")) {
            List<Long> metrics = new ArrayList<>();
            for (JsonNode metric : row.path("metricValues")) {
                try {
                    metrics.add(Long.parseLong(metric.path("value").asText()));
                } catch (NumberFormatException ex) {
                    throw new GoogleAnalyticsException("GA4 Data API returned a metric that is not an integer");
                }
            }
            rows.add(new Row(row.path("dimensionValues").path(0).path("value").asText(), metrics));
        }
        return rows;
    }

    /** Concurrent callers may both sign in when the token expires; that is harmless and avoids waiting on a lock. */
    private String accessToken() {
        AccessToken token = cachedToken;
        if (token != null && Instant.now().isBefore(token.refreshAt())) {
            return token.value();
        }
        String form = "grant_type=" + URLEncoder.encode(GRANT_TYPE, StandardCharsets.UTF_8)
                + "&assertion=" + URLEncoder.encode(assertion(credentials()), StandardCharsets.UTF_8);
        JsonNode response = send(HttpRequest.newBuilder(URI.create(tokenUrl))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(), "Google token endpoint");
        String value = response.path("access_token").asText();
        // Also keeps odd characters out of the header: the JDK quotes a rejected header value in its exception.
        if (!value.matches("[\\x21-\\x7E]+")) {
            throw new GoogleAnalyticsException("Google token endpoint returned no usable access token");
        }
        Instant refreshAt = Instant.now().plusSeconds(response.path("expires_in").asLong()).minus(TOKEN_MARGIN);
        cachedToken = new AccessToken(value, refreshAt);
        return value;
    }

    @SuppressWarnings("deprecation") // audience().single(): Google documents "aud" as a string, not an array.
    private static String assertion(Credentials credentials) {
        Instant now = Instant.now();
        try {
            return Jwts.builder()
                    .header().type("JWT").keyId(credentials.keyId()).and()
                    .issuer(credentials.clientEmail())
                    .claim("scope", SCOPE)
                    .audience().single(AUDIENCE)
                    .issuedAt(Date.from(now))
                    .expiration(Date.from(now.plus(Duration.ofMinutes(30))))
                    .signWith(credentials.privateKey(), Jwts.SIG.RS256)
                    .compact();
        } catch (RuntimeException ex) {
            throw invalidCredentials("private_key cannot sign RS256");
        }
    }

    /** Raw JSON key file or its base64. Causes are dropped on purpose: parser messages can quote the content. */
    private Credentials credentials() {
        JsonNode node;
        try {
            String text = serviceAccountJson.startsWith("{") ? serviceAccountJson
                    : new String(Base64.getMimeDecoder().decode(serviceAccountJson), StandardCharsets.UTF_8);
            node = json.readTree(text);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            throw invalidCredentials("not a JSON key file, nor the base64 of one");
        }
        String clientEmail = node.path("client_email").asText();
        String pem = node.path("private_key").asText();
        if (clientEmail.isEmpty() || pem.isEmpty()) {
            throw invalidCredentials("client_email or private_key is missing");
        }
        try {
            byte[] der = Base64.getDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""));
            PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            String keyId = node.path("private_key_id").asText();
            return new Credentials(clientEmail, keyId.isEmpty() ? null : keyId, key);
        } catch (Exception ex) {
            throw invalidCredentials("private_key is not a PKCS#8 RSA key");
        }
    }

    private static GoogleAnalyticsException invalidCredentials(String reason) {
        return new GoogleAnalyticsException("GA4_SERVICE_ACCOUNT_JSON is invalid: " + reason);
    }

    private JsonNode send(HttpRequest request, String target) {
        // HttpRequest.timeout() stops at the response headers; waiting on the future also bounds the body.
        CompletableFuture<HttpResponse<String>> call = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> response;
        try {
            response = call.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            call.cancel(true);
            throw new GoogleAnalyticsException(target + " did not answer within " + requestTimeout.toMillis() + " ms");
        } catch (InterruptedException ex) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new GoogleAnalyticsException(target + " call was interrupted");
        } catch (ExecutionException ex) {
            throw new GoogleAnalyticsException(target + " is unreachable: " + ex.getCause());
        }
        JsonNode body;
        try {
            body = json.readTree(response.body());
        } catch (JsonProcessingException ex) {
            body = json.missingNode();
        }
        if (response.statusCode() != 200) {
            throw new GoogleAnalyticsException(target + " answered " + response.statusCode() + " " + errorDetail(body));
        }
        if (!body.isObject()) {
            throw new GoogleAnalyticsException(target + " answered 200 without a JSON object");
        }
        return body;
    }

    /** {@code {error: {status, message}}} (Data API) or {@code {error, error_description}} (token endpoint). */
    private static String errorDetail(JsonNode body) {
        JsonNode error = body.path("error");
        String detail = error.isObject()
                ? error.path("status").asText() + ": " + error.path("message").asText()
                : error.asText() + ": " + body.path("error_description").asText();
        return detail.length() > MAX_ERROR_LENGTH ? detail.substring(0, MAX_ERROR_LENGTH) : detail;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
