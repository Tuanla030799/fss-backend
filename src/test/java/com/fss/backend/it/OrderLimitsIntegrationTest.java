package com.fss.backend.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Checkout input rules and the limits that keep junk orders out. */
@TestPropertySource(properties = {"app.orders.max-per-ip-per-hour=3", "app.orders.max-per-phone-per-day=2"})
class OrderLimitsIntegrationTest extends MongoIntegrationTest {
    @Test
    void phoneIsValidatedAndStoredInOneNotationWithTheContact() throws Exception {
        String sku = sku(50);
        String address = address();
        for (String invalid : List.of("12345", "0123456789", "0900000000", "not a phone")) {
            order(sku, invalid, address, null).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PHONE"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Số điện thoại không hợp lệ")));
        }

        String phone = phone();
        String typed = "+84 " + phone.substring(1, 3) + " " + phone.substring(3, 6) + "." + phone.substring(6);
        JsonNode created = body(order(sku, typed, address, "  https://facebook.com/nguoi.mua  ")
                .andExpect(status().isOk()).andReturn()).at("/data/order");
        assertEquals(phone, created.get("customerPhone").asText());
        assertEquals("https://facebook.com/nguoi.mua", created.get("contactLink").asText());

        JsonNode stored = body(mvc.perform(admin(get("/api/admin/orders/" + created.get("id").asText()))).andReturn()).at("/data/order");
        assertEquals(phone, stored.get("customerPhone").asText());
        assertEquals("https://facebook.com/nguoi.mua", stored.get("contactLink").asText());

        // The contact is optional; blank means none.
        JsonNode without = body(order(sku, phone(), address(), "   ").andExpect(status().isOk()).andReturn()).at("/data/order");
        assertTrue(without.get("contactLink").isNull());
    }

    @Test
    void oversizedFieldsAreRejected() throws Exception {
        String sku = sku(5);
        Map<String, Object> body = body(sku, phone(), null);
        body.put("contactLink", "x".repeat(301));
        body.put("note", "x".repeat(1001));
        JsonNode error = body(mvc.perform(jsonBody(post("/api/orders"), body)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR")).andReturn());
        List<String> fields = error.get("errors").findValuesAsText("field");
        assertTrue(fields.contains("contactLink") && fields.contains("note"), fields.toString());
    }

    @Test
    void onePhoneNumberCanOnlyPlaceAFewOrdersPerDay() throws Exception {
        String sku = sku(50);
        String phone = phone();
        // Written differently each time, and from a different address each time: still the same phone.
        order(sku, phone, address(), null).andExpect(status().isOk());
        order(sku, "+84" + phone.substring(1), address(), null).andExpect(status().isOk());
        order(sku, phone.substring(0, 4) + " " + phone.substring(4), address(), null).andExpect(status().is(429))
                .andExpect(jsonPath("$.code").value("TOO_MANY_ORDERS"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Bạn đã đặt nhiều đơn")));
        assertEquals(48, stock(sku), "a refused order keeps no stock");
    }

    @Test
    void oneAddressCanOnlyPlaceAFewOrdersPerHour() throws Exception {
        String sku = sku(4);
        String address = address();
        // An order that fails does not use up the allowance.
        mvc.perform(jsonBody(post("/api/orders"), Map.of("customerName", "Khách", "customerPhone", phone(), "shippingAddress", "HN",
                        "items", List.of(Map.of("skuId", sku, "quantity", 99)))).header("X-Forwarded-For", address))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("OUT_OF_STOCK"));

        for (int i = 0; i < 3; i++) order(sku, phone(), address, null).andExpect(status().isOk());
        // The client's own X-Forwarded-For entries do not help: only the last one, added by our proxy, counts.
        mvc.perform(jsonBody(post("/api/orders"), body(sku, phone(), null)).header("X-Forwarded-For", address() + ", " + address))
                .andExpect(status().is(429)).andExpect(jsonPath("$.code").value("TOO_MANY_ORDERS"));
        assertEquals(1, stock(sku));

        // Another address is not affected.
        order(sku, phone(), address(), null).andExpect(status().isOk());
    }

    private ResultActions order(String sku, String phone, String address, String contact) throws Exception {
        return mvc.perform(jsonBody(post("/api/orders"), body(sku, phone, contact)).header("X-Forwarded-For", address));
    }

    private static Map<String, Object> body(String sku, String phone, String contact) {
        Map<String, Object> body = new HashMap<>(Map.of("customerName", "Khách", "customerPhone", phone, "shippingAddress", "HN",
                "items", List.of(Map.of("skuId", sku, "quantity", 1))));
        if (contact != null) body.put("contactLink", contact);
        return body;
    }

    /** A valid number nobody else in this database has used. */
    private static String phone() {
        return "09012" + String.format("%05d", ThreadLocalRandom.current().nextInt(100_000));
    }

    private static String address() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        return "198.51." + random.nextInt(256) + "." + random.nextInt(256);
    }

    private int stock(String skuId) {
        return mongo.findById(UUID.fromString(skuId), com.fss.backend.catalog.sku.SkuDocument.class).stock();
    }

    private String sku(int stock) throws Exception {
        JsonNode master = body(mvc.perform(admin(get("/api/admin/master-data"))).andReturn()).get("data");
        String size = master.get("sizes").get(0).get("id").asText();
        String color = master.get("colors").get(0).get("id").asText();
        String category = createId("/api/admin/categories", Map.of("name", unique("Cat")));
        String skuCode = unique("LIM");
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
}
