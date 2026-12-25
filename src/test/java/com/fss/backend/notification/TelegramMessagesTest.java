package com.fss.backend.notification;

import com.fss.backend.sales.order.Order;
import com.fss.backend.sales.order.OrderDetail;
import com.fss.backend.sales.order.OrderItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TelegramMessagesTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    @Test
    void newOrderListsCustomerItemsAndTotals() {
        String text = TelegramMessages.newOrder(new OrderDetail(order("  giao giờ hành chính ", " fb.com/nguyenvana ", "250000.00", "30000.00"), List.of(
                item("Giày Chạy Bộ", "Đen", "42", 2, "2500000.00"),
                item("Dép Lê", null, "DEFAULT", 1, "300000.50"))), ZONE);

        assertEquals("""
                🛒 Đơn hàng mới SHOE-1
                Thời gian: 25/12/2026 19:30

                Khách: Nguyễn Văn A
                SĐT: 0911111111
                Liên hệ: fb.com/nguyenvana
                Địa chỉ: 12 Lê Lợi, Q1
                Ghi chú: giao giờ hành chính

                Sản phẩm:
                1. Giày Chạy Bộ - Đen, size 42 × 2 = 2.500.000 ₫
                2. Dép Lê × 1 = 300.000,5 ₫

                Tạm tính: 2.800.000,5 ₫
                Giảm giá: -250.000 ₫
                Phí vận chuyển: 30.000 ₫
                Tổng cộng: 2.580.000,5 ₫""", text);
    }

    @Test
    void newOrderWithoutDiscountOrShippingShowsOnlyTheTotal() {
        String text = TelegramMessages.newOrder(new OrderDetail(order(null, null, "0.00", "0.00"),
                List.of(item("Giày", "Trắng", "40", 1, "2800000.50"))), ZONE);
        assertFalse(text.contains("Tạm tính"));
        assertFalse(text.contains("Ghi chú"));
        assertFalse(text.contains("Email"));
        assertFalse(text.contains("Liên hệ"));
        assertTrue(text.endsWith("Tổng cộng: 2.580.000,5 ₫"));
    }

    @Test
    void hugeOrderStaysWithinTheTelegramLimit() {
        List<OrderItem> items = new ArrayList<>();
        for (int i = 0; i < 500; i++) items.add(item("Giày ".repeat(60) + i, "Đen", "42", 1, "1000.00"));
        Order longest = new Order(UUID.randomUUID(), "SHOE-1", "n".repeat(5000), "0".repeat(5000), "e".repeat(5000), "c".repeat(5000),
                "a".repeat(5000), "x".repeat(5000), "PENDING", null, null, null, "UNPAID", null, null, "PENDING", null, null,
                new BigDecimal("999999999999.99"), new BigDecimal("999999999999.99"), new BigDecimal("999999999999.99"),
                new BigDecimal("999999999999.99"), OffsetDateTime.parse("2026-12-25T12:30:00Z"));

        String text = TelegramMessages.newOrder(new OrderDetail(longest, items), ZONE);

        assertTrue(text.length() <= TelegramMessages.MAX_LENGTH, "length " + text.length());
        assertTrue(text.contains("… và 485 sản phẩm khác\n"));
        assertTrue(text.endsWith("Tổng cộng: 999.999.999.999,99 ₫"), "the total must survive");
    }

    @Test
    void errorShowsCauseFramesRepeatsAndThePause() {
        ErrorEvent event = new ErrorEvent("c.f.b.Probe", "Failed {}", "Failed 7", "IllegalStateException: outer",
                "IOException: disk", List.of("at com.fss.backend.A.a(A.java:1)"));
        String text = TelegramMessages.error(event,
                new ErrorThrottle.Decision(true, 4, Instant.parse("2026-12-25T13:05:00Z")), ZONE);

        assertEquals("""
                ⚠️ Lỗi backend
                Failed 7
                IllegalStateException: outer
                Nguyên nhân: IOException: disk
                  at com.fss.backend.A.a(A.java:1)
                Nguồn: c.f.b.Probe

                Lỗi này đã lặp lại thêm 4 lần kể từ tin báo trước.

                Quá nhiều lỗi trong một giờ: tạm ngừng báo lỗi đến 20:05. Xem chi tiết ở trang Nhật ký backend.""", text);
        assertEquals(event.key(), new ErrorEvent("c.f.b.Probe", "Failed {}", "Failed 8", "IllegalStateException: other",
                null, event.frames()).key(), "details of one occurrence are not part of the key");
    }

    @Test
    void backupDownloadNamesTheAccountTimeAndAddress() {
        String text = TelegramMessages.backupDownloaded("Cơ sở dữ liệu", "Chủ Shop (owner@example.com)", "203.0.113.7",
                Instant.parse("2026-12-25T08:40:00Z"), ZONE);

        assertEquals("""
                🔐 Có người tải bản sao lưu
                Loại: Cơ sở dữ liệu
                Tài khoản: Chủ Shop (owner@example.com)
                Thời gian: 25/12/2026 15:40
                Địa chỉ IP: 203.0.113.7

                Nếu không phải người của shop, hãy đổi mật khẩu tài khoản này ngay.""", text);
        assertTrue(TelegramMessages.backupDownloaded("Ảnh", "x".repeat(5000), null, Instant.EPOCH, ZONE).length() < 400,
                "long values are cut and a missing address is left out");
    }

    @Test
    void driveBackupListsTheUploadedFilesAndWhoStartedIt() {
        java.util.Map<String, Long> files = new java.util.LinkedHashMap<>();
        files.put("database-2026-12-25-0300.zip", 3_355_443L);
        files.put("images-2026-11.zip", 47_185_920L);
        Instant at = Instant.parse("2026-12-25T08:40:00Z");

        assertEquals("""
                ☁️ Đã sao lưu lên Google Drive
                Kiểu chạy: thủ công, Chủ Shop (owner@example.com)
                Thời gian: 25/12/2026 15:40
                - database-2026-12-25-0300.zip (3,2 MB)
                - images-2026-11.zip (45 MB)""", TelegramMessages.backupUploaded("Chủ Shop (owner@example.com)", files, at, ZONE));
        assertTrue(TelegramMessages.backupUploaded(null, files, at, ZONE).contains("Kiểu chạy: tự động\n"));
    }

    private static Order order(String note, String contact, String discount, String shipping) {
        return new Order(UUID.randomUUID(), "SHOE-1", "Nguyễn Văn A", "0911111111", " ", contact, "12 Lê Lợi, Q1", note, "PENDING",
                null, null, null, "UNPAID", null, null, "PENDING", null, null, new BigDecimal("2800000.50"),
                new BigDecimal(discount), new BigDecimal(shipping), new BigDecimal("2580000.50"),
                OffsetDateTime.parse("2026-12-25T12:30:00Z"));
    }

    private static OrderItem item(String product, String variant, String size, int quantity, String lineTotal) {
        return new OrderItem(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), product, "SKU", variant, size,
                BigDecimal.ONE, quantity, new BigDecimal(lineTotal));
    }
}
