package com.fss.backend.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fss.backend.auth.AuthRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The application with Telegram configured, talking to a local stand-in for the Bot API. The context is closed after
 * this class so its error-log hook does not stay attached while other test classes run.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TelegramNotificationIntegrationTest extends MongoIntegrationTest {
    private static final BlockingQueue<JsonNode> SENT = new LinkedBlockingQueue<>();
    private static final HttpServer TELEGRAM;

    @Autowired
    private AuthRepository admins;

    static {
        try {
            ObjectMapper mapper = new ObjectMapper();
            TELEGRAM = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            TELEGRAM.createContext("/bot42:test-token/sendMessage", exchange -> {
                SENT.add(mapper.readTree(exchange.getRequestBody().readAllBytes()));
                byte[] ok = "{\"ok\":true}".getBytes();
                exchange.sendResponseHeaders(200, ok.length);
                exchange.getResponseBody().write(ok);
                exchange.close();
            });
            TELEGRAM.start();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @DynamicPropertySource
    static void telegramProperties(DynamicPropertyRegistry registry) {
        registry.add("app.telegram.bot-token", () -> "42:test-token");
        registry.add("app.telegram.chat-id", () -> "-1009");
        registry.add("app.telegram.api-base-url", () -> "http://127.0.0.1:" + TELEGRAM.getAddress().getPort());
    }

    @AfterAll
    static void stopTelegram() {
        TELEGRAM.stop(0);
    }

    @Test
    void announcesCommittedOrdersOnlyAndEachErrorOnce() throws Exception {
        String sku = sku(1);
        Logger probe = LoggerFactory.getLogger("com.fss.backend.it.Probe");
        SENT.clear();

        // 1. A repeated error is announced once.
        for (int attempt = 1; attempt <= 3; attempt++) {
            probe.error("Probe failed attempt={}", attempt, new IllegalStateException("outer", new IOException("disk full")));
        }
        // 2. An order that is placed.
        String orderCode = body(mvc.perform(jsonBody(post("/api/orders"), order(sku))).andExpect(status().isOk()).andReturn())
                .at("/data/order/orderCode").asText();
        // 3. An order that is rejected (no stock left) announces nothing.
        mvc.perform(jsonBody(post("/api/orders"), order(sku))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("OUT_OF_STOCK"));
        // 4. Warnings are not errors; a different error is announced.
        probe.warn("Only a warning");
        probe.error("Another failure");

        JsonNode error = next();
        assertEquals("-1009", error.get("chat_id").asText());
        String errorText = error.get("text").asText();
        assertTrue(errorText.startsWith("⚠️ Lỗi backend\nProbe failed attempt=1\nIllegalStateException: outer\nNguyên nhân: IOException: disk full\n"), errorText);
        assertTrue(errorText.contains("at com.fss.backend.it.TelegramNotificationIntegrationTest."), errorText);

        String orderText = next().get("text").asText();
        assertTrue(orderText.startsWith("🛒 Đơn hàng mới " + orderCode + "\n"), orderText);
        assertTrue(orderText.contains("Khách: Người Mua\nSĐT: 0912345678\nLiên hệ: zalo 0912345678\nĐịa chỉ: 12 Lê Lợi\n"), orderText);
        assertTrue(orderText.contains(" × 1 = 1.250.000 ₫\n"), orderText);
        assertTrue(orderText.endsWith("Tổng cộng: 1.250.000 ₫"), orderText);

        assertTrue(next().get("text").asText().contains("Another failure"));
        assertNull(SENT.poll(300, TimeUnit.MILLISECONDS), "nothing else is sent");
    }

    @Test
    void announcesEveryBackupDownloadWithTheAccountAndItsAddress() throws Exception {
        UUID id = UUID.randomUUID();
        String email = unique("owner") + "@example.com";
        admins.insertAdmin(id, "Chủ Shop", email, "x", "ADMIN");
        adminToken = "Bearer " + jwtProvider.newAccessToken(id, "ADMIN");
        SENT.clear();

        // Asking for a ticket downloads nothing yet, so it is not announced.
        String ticket = body(mvc.perform(admin(jsonBody(post("/api/admin/backups/tickets"), Map.of("type", "DATABASE"))))
                .andExpect(status().isOk()).andReturn()).at("/data/ticket").asText();
        assertNull(SENT.poll(300, TimeUnit.MILLISECONDS), "a ticket alone is not a download");

        // The address added by our own proxy is the last one; earlier entries are whatever the client sent.
        mvc.perform(get("/api/backups/download").param("ticket", ticket).header("X-Forwarded-For", "10.9.9.9, 203.0.113.7"))
                .andExpect(status().isOk());
        String database = next().get("text").asText();
        assertTrue(database.startsWith("🔐 Có người tải bản sao lưu\nLoại: Cơ sở dữ liệu (khách hàng, đơn hàng, tài khoản quản trị)\n"
                + "Tài khoản: Chủ Shop (" + email + ")\nThời gian: "), database);
        assertTrue(database.contains("\nĐịa chỉ IP: 203.0.113.7\n"), database);

        // A used or made-up ticket downloads nothing.
        mvc.perform(get("/api/backups/download").param("ticket", ticket)).andExpect(status().isForbidden());

        mvc.perform(admin(get("/api/admin/backups/images")).header("X-Forwarded-For", "198.51.100.4")).andExpect(status().isOk());
        String images = next().get("text").asText();
        assertTrue(images.contains("Loại: Ảnh (trình duyệt tải thẳng từ máy chủ ảnh)\nTài khoản: Chủ Shop (" + email + ")\n"), images);
        assertTrue(images.contains("\nĐịa chỉ IP: 198.51.100.4\n"), images);

        assertNull(SENT.poll(300, TimeUnit.MILLISECONDS), "nothing else is sent");
    }

    private static JsonNode next() throws InterruptedException {
        JsonNode message = SENT.poll(10, TimeUnit.SECONDS);
        assertNotNull(message, "no Telegram message was sent");
        return message;
    }

    private String sku(int stock) throws Exception {
        JsonNode master = body(mvc.perform(admin(get("/api/admin/master-data"))).andReturn()).get("data");
        String size = master.get("sizes").get(0).get("id").asText();
        String color = master.get("colors").get(0).get("id").asText();
        String category = createId("/api/admin/categories", Map.of("name", unique("Cat")));
        String skuCode = unique("TG");
        UUID variant = UUID.randomUUID();
        createId("/api/admin/products", Map.of("categoryId", category, "name", unique("Shoe"), "status", "ACTIVE",
                "variants", List.of(Map.of("clientId", variant.toString(), "name", "V", "colorId", color)),
                "skus", List.of(Map.of("variantClientId", variant.toString(), "skuCode", skuCode, "sizeId", size,
                        "price", new BigDecimal("1250000"), "stock", stock))));
        return mongo.findOne(org.springframework.data.mongodb.core.query.Query.query(
                        org.springframework.data.mongodb.core.query.Criteria.where("skuCode").is(skuCode)),
                com.fss.backend.catalog.sku.SkuDocument.class).id().toString();
    }

    private String createId(String url, Object payload) throws Exception {
        return body(mvc.perform(admin(jsonBody(post(url), payload))).andExpect(status().isOk()).andReturn()).get("data").get("id").asText();
    }

    private static Map<String, Object> order(String skuId) {
        return Map.of("customerName", "Người Mua", "customerPhone", "+84 91 234 5678", "contactLink", " zalo 0912345678 ", "shippingAddress", "12 Lê Lợi",
                "items", List.of(Map.of("skuId", skuId, "quantity", 1)));
    }
}
