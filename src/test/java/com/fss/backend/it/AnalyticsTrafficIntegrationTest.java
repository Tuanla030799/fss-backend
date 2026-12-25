package com.fss.backend.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fss.backend.analytics.AnalyticsRepository;
import com.fss.backend.analytics.AnalyticsService;
import com.fss.backend.analytics.GoogleAnalyticsClient;
import com.fss.backend.catalog.product.ProductDocument;
import com.fss.backend.common.ApiException;
import com.fss.backend.common.ErrorCode;
import com.fss.backend.content.blog.BlogPostDocument;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The traffic endpoint against an in-process stand-in for Google (token endpoint and GA4 Data API). Reports are cached
 * per {@code days} in the shared context, so each test uses its own value.
 */
@ExtendWith(OutputCaptureExtension.class)
class AnalyticsTrafficIntegrationTest extends MongoIntegrationTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String URL = "/api/admin/analytics/traffic";
    private static final String ACCESS_TOKEN = "stub-access-token-value";
    private static final KeyPair KEYS = rsaKeys();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final AtomicInteger TOKEN_CALLS = new AtomicInteger();
    private static final AtomicInteger REPORT_CALLS = new AtomicInteger();
    private static volatile String lastAssertion;
    private static volatile String lastAuthorization;
    private static volatile JsonNode lastReportRequest;
    private static volatile int reportStatus;
    private static volatile String reportBody;
    private static volatile long reportDelayMs;

    private static final ExecutorService STUB_THREADS = Executors.newCachedThreadPool();
    private static final HttpServer GOOGLE = startGoogle();

    @Autowired
    private AnalyticsRepository analyticsRepository;
    private final List<Object> inserted = new ArrayList<>();

    @DynamicPropertySource
    static void analyticsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.analytics.ga4.property-id", () -> "123456789");
        registry.add("app.analytics.ga4.service-account-json", () -> base64(keyFile(privateKeyPem())));
        registry.add("app.analytics.ga4.data-api-base-url", AnalyticsTrafficIntegrationTest::googleUrl);
        registry.add("app.analytics.ga4.token-url", () -> googleUrl() + "/token");
    }

    @AfterAll
    static void stopGoogle() {
        GOOGLE.stop(0);
        STUB_THREADS.shutdownNow();
    }

    @BeforeEach
    void healthyGoogle() {
        reportStatus = 200;
        reportBody = reports("", "", "", "", "");
        reportDelayMs = 0;
    }

    /** These records have no category: they must not show up in the lists other test classes read. */
    @AfterEach
    void removeInserted() {
        inserted.forEach(mongo::remove);
    }

    @Test
    void reportsTotalsEveryDayAndTheMostViewedPages() throws Exception {
        LocalDate today = LocalDate.now(ZONE);
        String product = unique("giay").toLowerCase();
        String deletedProduct = unique("cu").toLowerCase();
        String blog = unique("bai").toLowerCase();
        insertProduct(product, "Giày A", false);
        insertProduct(deletedProduct, "Đã xoá", true);
        insertBlog(blog, "Bài viết B");

        StringBuilder products = new StringBuilder();
        // The most viewed single path, but the merged product below has more views.
        products.append(row("/products/" + deletedProduct, 50, 30)).append(',');
        products.append(row("/products/" + product, 40, 20)).append(',');
        products.append(row("/products/" + product + "/", 15, 5)).append(',');
        products.append(row("/products/" + product.replace("-", "%2D"), 5, 2)).append(',');
        products.append(row("/products/", 900, 800)).append(',');
        products.append(row("/products/" + product + "/reviews", 700, 600)).append(',');
        products.append(row("/products/%zz", 3, 3));
        for (int i = 0; i < 12; i++) products.append(',').append(row("/products/khac-" + i, 2, 1));
        reportBody = reports(row(null, 1000, 300, 400), row(null, 800, 200, 250),
                row(compact(today), 7, 4) + "," + row(compact(today.minusDays(7)), 9, 6),
                products.toString(), row("/blogs", 99, 9) + "," + row("/blogs/" + blog, 12, 8));

        JsonNode data = traffic(8);

        assertTrue(data.get("configured").asBoolean());
        assertEquals(json.readTree("{\"from\":\"" + today.minusDays(7) + "\",\"to\":\"" + today + "\",\"days\":8}"), data.get("range"));
        assertEquals(json.readTree("{\"views\":1000,\"visitors\":300,\"sessions\":400}"), data.get("totals"));
        assertEquals(json.readTree("{\"views\":800,\"visitors\":200,\"sessions\":250}"), data.get("previousTotals"));
        Instant.parse(data.get("generatedAt").asText());

        JsonNode daily = data.get("daily");
        assertEquals(8, daily.size());
        for (int i = 0; i < 8; i++) {
            long views = i == 0 ? 9 : i == 7 ? 7 : 0;
            long visitors = i == 0 ? 6 : i == 7 ? 4 : 0;
            assertEquals(json.readTree("{\"date\":\"" + today.minusDays(7 - i) + "\",\"views\":" + views + ",\"visitors\":" + visitors + "}"),
                    daily.get(i));
        }

        JsonNode top = data.get("topProducts");
        assertEquals(10, top.size());
        assertEquals(page(product, "Giày A", "/products/" + product, 60, 27), top.get(0));
        assertEquals(page(deletedProduct, null, "/products/" + deletedProduct, 50, 30), top.get(1));
        assertEquals(page("%zz", null, "/products/%25zz", 3, 3), top.get(2));
        assertEquals(1, data.get("topBlogs").size());
        assertEquals(page(blog, "Bài viết B", "/blogs/" + blog, 12, 8), data.get("topBlogs").get(0));

        assertGoogleRequests(today);
    }

    /** What Google documents for the service account sign-in and for batchRunReports. */
    private void assertGoogleRequests(LocalDate today) throws Exception {
        assertEquals("Bearer " + ACCESS_TOKEN, lastAuthorization);
        Jwts.parser().verifyWith(KEYS.getPublic()).build().parseSignedClaims(lastAssertion);
        String[] parts = lastAssertion.split("\\.");
        JsonNode header = json.readTree(Base64.getUrlDecoder().decode(parts[0]));
        JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertEquals("RS256", header.get("alg").asText());
        assertEquals("JWT", header.get("typ").asText());
        assertEquals("stub-key-id", header.get("kid").asText());
        assertEquals("stub@example.iam.gserviceaccount.com", claims.get("iss").asText());
        assertEquals("https://www.googleapis.com/auth/analytics.readonly", claims.get("scope").asText());
        assertTrue(claims.get("aud").isTextual());
        assertEquals("https://oauth2.googleapis.com/token", claims.get("aud").asText());
        long lifetime = claims.get("exp").asLong() - claims.get("iat").asLong();
        assertTrue(lifetime > 0 && lifetime <= 3600);

        JsonNode requests = lastReportRequest.get("requests");
        assertEquals(5, requests.size());
        String current = "[{\"startDate\":\"" + today.minusDays(7) + "\",\"endDate\":\"" + today + "\"}]";
        for (int i : new int[]{0, 2, 3, 4}) assertEquals(json.readTree(current), requests.get(i).get("dateRanges"));
        assertEquals(json.readTree("[{\"startDate\":\"" + today.minusDays(15) + "\",\"endDate\":\"" + today.minusDays(8) + "\"}]"),
                requests.get(1).get("dateRanges"));
        assertEquals(json.readTree("[{\"name\":\"screenPageViews\"},{\"name\":\"totalUsers\"},{\"name\":\"sessions\"}]"),
                requests.get(0).get("metrics"));
        assertFalse(requests.get(0).has("dimensions"));
        assertEquals(json.readTree("[{\"name\":\"date\"}]"), requests.get(2).get("dimensions"));
        assertEquals(json.readTree("[{\"name\":\"pagePath\"}]"), requests.get(3).get("dimensions"));
        assertEquals("/products/", requests.get(3).at("/dimensionFilter/filter/stringFilter/value").asText());
        assertEquals("BEGINS_WITH", requests.get(3).at("/dimensionFilter/filter/stringFilter/matchType").asText());
        assertEquals("/blogs/", requests.get(4).at("/dimensionFilter/filter/stringFilter/value").asText());
        assertTrue(requests.get(3).get("limit").asInt() > 10);
    }

    @Test
    void keepsTheReportAndTheAccessTokenInMemory() throws Exception {
        reportBody = reports(row(null, 5, 4, 3), "", "", "", "");
        JsonNode first = traffic(9);
        int reportCalls = REPORT_CALLS.get();
        int tokenCalls = TOKEN_CALLS.get();

        reportBody = reports(row(null, 50, 40, 30), "", "", "", "");
        assertEquals(first, traffic(9));
        assertEquals(reportCalls, REPORT_CALLS.get());

        assertEquals(50, traffic(10).get("totals").get("views").asLong(), "another period has its own report");
        assertEquals(reportCalls + 1, REPORT_CALLS.get());
        assertEquals(tokenCalls, TOKEN_CALLS.get(), "the access token is reused");
    }

    @Test
    void googleErrorIs503AndIsNotCached(CapturedOutput output) throws Exception {
        reportStatus = 403;
        reportBody = "{\"error\":{\"code\":403,\"message\":\"User does not have sufficient permissions\",\"status\":\"PERMISSION_DENIED\"}}";
        assertUnavailable(11);
        assertTrue(output.getAll().contains("403 PERMISSION_DENIED: User does not have sufficient permissions"));

        reportStatus = 200;
        for (String broken : List.of("not json", "{}", "[]")) {
            reportBody = broken;
            assertUnavailable(11);
        }

        reportBody = reports(row(null, 5, 4, 3), "", "", "", "");
        assertEquals(5, traffic(11).get("totals").get("views").asLong());
        assertFalse(output.getAll().contains(ACCESS_TOKEN));
        assertFalse(output.getAll().contains(lastAssertion));
    }

    @Test
    void slowGoogleIsUnavailable() {
        reportDelayMs = 3000;
        assertServiceUnavailable(service("123456789", keyFile(privateKeyPem()), Duration.ofMillis(500)));
    }

    @Test
    void acceptsTheRawKeyFile() {
        assertTrue(service("123456789", keyFile(privateKeyPem()), Duration.ofSeconds(5)).traffic(7).configured());
    }

    @Test
    void wrongSettingsAreUnavailableWithoutLeakingTheKeyNorCallingGoogle(CapturedOutput output) {
        int calls = TOKEN_CALLS.get() + REPORT_CALLS.get();
        String secret = "c2VjcmV0LWtleS1tYXRlcmlhbA";
        for (String credentials : List.of(secret, "{\"private_key\": " + secret, "{}", "%%%",
                keyFile("-----BEGIN PRIVATE KEY-----\n" + secret + "\n-----END PRIVATE KEY-----\n"))) {
            assertServiceUnavailable(service("123456789", credentials, Duration.ofSeconds(5)));
        }
        assertServiceUnavailable(service("G-ABC123", keyFile(privateKeyPem()), Duration.ofSeconds(5)));

        assertTrue(output.getAll().contains("GA4_SERVICE_ACCOUNT_JSON is invalid"));
        assertTrue(output.getAll().contains("GA4_PROPERTY_ID must be the numeric property id"));
        assertFalse(output.getAll().contains(secret));

        // Either setting missing: not configured, so not an error.
        assertFalse(service("", keyFile(privateKeyPem()), Duration.ofSeconds(5)).traffic(7).configured());
        assertFalse(service("123456789", " ", Duration.ofSeconds(5)).traffic(7).configured());
        assertEquals(calls, TOKEN_CALLS.get() + REPORT_CALLS.get());
    }

    // ------------------------------------------------------------------ helpers

    private AnalyticsService service(String propertyId, String credentials, Duration timeout) {
        return new AnalyticsService(new GoogleAnalyticsClient(json, propertyId, credentials, googleUrl(),
                googleUrl() + "/token", timeout), analyticsRepository, ZONE.getId(), Duration.ofMinutes(10));
    }

    private static void assertServiceUnavailable(AnalyticsService service) {
        ApiException ex = assertThrows(ApiException.class, () -> service.traffic(7));
        assertEquals(503, ex.status().value());
        assertEquals(ErrorCode.ANALYTICS_UNAVAILABLE, ex.code());
    }

    private JsonNode traffic(int days) throws Exception {
        return body(mvc.perform(admin(get(URL + "?days=" + days))).andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true)).andReturn()).get("data");
    }

    private void assertUnavailable(int days) throws Exception {
        mvc.perform(admin(get(URL + "?days=" + days))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("ANALYTICS_UNAVAILABLE"));
    }

    private JsonNode page(String slug, String name, String path, long views, long visitors) {
        return json.createObjectNode().put("slug", slug).put("name", name).put("path", path)
                .put("views", (int) views).put("visitors", (int) visitors);
    }

    private void insertProduct(String slug, String name, boolean deleted) {
        Instant now = Instant.now();
        inserted.add(mongo.insert(new ProductDocument(UUID.randomUUID(), UUID.randomUUID(), null, null, name, slug, null, null, List.of(),
                "INACTIVE", false, null, List.of(), null, null, now, now, deleted, deleted ? now : null)));
    }

    private void insertBlog(String slug, String title) {
        Instant now = Instant.now();
        inserted.add(mongo.insert(new BlogPostDocument(UUID.randomUUID(), title, slug, null, "<p>x</p>", List.of(), null, "INACTIVE", null,
                null, null, now, now, false, null)));
    }

    private static String compact(LocalDate day) {
        return day.format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    private static String row(String dimension, long... metrics) {
        List<String> values = new ArrayList<>();
        for (long metric : metrics) values.add("{\"value\":\"" + metric + "\"}");
        String dimensions = dimension == null ? "" : "\"dimensionValues\":[{\"value\":\"" + dimension + "\"}],";
        return "{" + dimensions + "\"metricValues\":[" + String.join(",", values) + "]}";
    }

    /** Like Google, a report without data has no "rows" at all. */
    private static String reports(String... rows) {
        List<String> reports = new ArrayList<>();
        for (String r : rows) {
            reports.add(r.isEmpty() ? "{\"kind\":\"analyticsData#runReport\"}"
                    : "{\"rows\":[" + r + "],\"kind\":\"analyticsData#runReport\"}");
        }
        return "{\"reports\":[" + String.join(",", reports) + "],\"kind\":\"analyticsData#batchRunReports\"}";
    }

    private static String keyFile(String privateKey) {
        try {
            return MAPPER.writeValueAsString(Map.of("type", "service_account", "private_key_id", "stub-key-id",
                    "private_key", privateKey, "client_email", "stub@example.iam.gserviceaccount.com"));
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String privateKeyPem() {
        return "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(KEYS.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static KeyPair rsaKeys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String googleUrl() {
        return "http://127.0.0.1:" + GOOGLE.getAddress().getPort();
    }

    private static HttpServer startGoogle() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(STUB_THREADS);
            server.createContext("/token", exchange -> {
                TOKEN_CALLS.incrementAndGet();
                String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String prefix = "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=";
                if (!form.startsWith(prefix)) {
                    respond(exchange, 400, "{\"error\":\"unsupported_grant_type\"}");
                    return;
                }
                lastAssertion = URLDecoder.decode(form.substring(prefix.length()), StandardCharsets.UTF_8);
                respond(exchange, 200, "{\"access_token\":\"" + ACCESS_TOKEN + "\",\"expires_in\":3599,\"token_type\":\"Bearer\"}");
            });
            server.createContext("/v1beta/properties/123456789:batchRunReports", exchange -> {
                REPORT_CALLS.incrementAndGet();
                lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
                lastReportRequest = MAPPER.readTree(exchange.getRequestBody());
                assertNotNull(lastReportRequest);
                if (reportDelayMs > 0) {
                    try {
                        Thread.sleep(reportDelayMs);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                respond(exchange, reportStatus, reportBody);
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
