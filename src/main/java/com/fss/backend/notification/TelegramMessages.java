package com.fss.backend.notification;

import com.fss.backend.sales.order.Order;
import com.fss.backend.sales.order.OrderDetail;
import com.fss.backend.sales.order.OrderItem;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Texts sent to the shop's Telegram group (plain text, Vietnamese). */
final class TelegramMessages {
    /** Telegram rejects messages longer than 4096 characters. */
    static final int MAX_LENGTH = 3900;
    // Sized so that the longest possible order still ends with its total instead of being cut off.
    private static final int MAX_ITEMS = 15;
    private static final int MAX_ITEM_NAME_LENGTH = 90;
    private static final int MAX_SHORT_FIELD_LENGTH = 100;
    private static final int MAX_CONTACT_LENGTH = 200;
    private static final int MAX_DETAIL_LENGTH = 300;
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private TelegramMessages() {
    }

    static String newOrder(OrderDetail detail, ZoneId zone) {
        Order order = detail.order();
        StringBuilder text = new StringBuilder("🛒 Đơn hàng mới ").append(order.orderCode()).append('\n');
        if (order.createdAt() != null) {
            text.append("Thời gian: ").append(DATE_TIME.format(order.createdAt().atZoneSameInstant(zone))).append('\n');
        }
        text.append('\n');
        line(text, "Khách", order.customerName(), MAX_SHORT_FIELD_LENGTH);
        line(text, "SĐT", order.customerPhone(), MAX_SHORT_FIELD_LENGTH);
        line(text, "Email", order.customerEmail(), MAX_SHORT_FIELD_LENGTH);
        line(text, "Liên hệ", order.contactLink(), MAX_CONTACT_LENGTH);
        line(text, "Địa chỉ", order.shippingAddress(), MAX_DETAIL_LENGTH);
        line(text, "Ghi chú", order.note(), MAX_DETAIL_LENGTH);

        text.append("\nSản phẩm:\n");
        List<OrderItem> items = detail.items();
        for (int i = 0; i < Math.min(items.size(), MAX_ITEMS); i++) {
            OrderItem item = items.get(i);
            text.append(i + 1).append(". ").append(truncate(itemName(item), MAX_ITEM_NAME_LENGTH)).append(" × ").append(item.quantity())
                    .append(" = ").append(money(item.lineTotal())).append('\n');
        }
        if (items.size() > MAX_ITEMS) text.append("… và ").append(items.size() - MAX_ITEMS).append(" sản phẩm khác\n");

        text.append('\n');
        if (isPositive(order.discountAmount()) || isPositive(order.shippingFee())) {
            text.append("Tạm tính: ").append(money(order.subtotalAmount())).append('\n');
        }
        if (isPositive(order.discountAmount())) text.append("Giảm giá: -").append(money(order.discountAmount())).append('\n');
        if (isPositive(order.shippingFee())) text.append("Phí vận chuyển: ").append(money(order.shippingFee())).append('\n');
        text.append("Tổng cộng: ").append(money(order.totalAmount()));
        return truncate(text.toString(), MAX_LENGTH);
    }

    static String error(ErrorEvent event, ErrorThrottle.Decision decision, ZoneId zone) {
        StringBuilder text = new StringBuilder("⚠️ Lỗi backend\n").append(truncate(event.message(), MAX_DETAIL_LENGTH)).append('\n');
        if (event.exception() != null) text.append(truncate(event.exception(), MAX_DETAIL_LENGTH)).append('\n');
        if (event.rootCause() != null) {
            text.append("Nguyên nhân: ").append(truncate(event.rootCause(), MAX_DETAIL_LENGTH)).append('\n');
        }
        event.frames().forEach(frame -> text.append("  ").append(frame).append('\n'));
        text.append("Nguồn: ").append(event.logger());
        if (decision.repeats() > 0) {
            text.append("\n\nLỗi này đã lặp lại thêm ").append(decision.repeats()).append(" lần kể từ tin báo trước.");
        }
        if (decision.pausedUntil() != null) {
            text.append("\n\nQuá nhiều lỗi trong một giờ: tạm ngừng báo lỗi đến ").append(time(decision.pausedUntil(), zone))
                    .append(". Xem chi tiết ở trang Nhật ký backend.");
        }
        return truncate(text.toString(), MAX_LENGTH);
    }

    static String backupDownloaded(String what, String account, String clientAddress, Instant at, ZoneId zone) {
        StringBuilder text = new StringBuilder("🔐 Có người tải bản sao lưu\n");
        line(text, "Loại", what, MAX_SHORT_FIELD_LENGTH);
        line(text, "Tài khoản", account, MAX_CONTACT_LENGTH);
        text.append("Thời gian: ").append(DATE_TIME.format(at.atZone(zone))).append('\n');
        line(text, "Địa chỉ IP", clientAddress, MAX_SHORT_FIELD_LENGTH);
        text.append("\nNếu không phải người của shop, hãy đổi mật khẩu tài khoản này ngay.");
        return truncate(text.toString(), MAX_LENGTH);
    }

    static String backupUploaded(String startedBy, Map<String, Long> files, Instant at, ZoneId zone) {
        StringBuilder text = new StringBuilder("☁️ Đã sao lưu lên Google Drive\n");
        text.append("Kiểu chạy: ").append(hasText(startedBy) ? "thủ công, " + truncate(startedBy.trim(), MAX_CONTACT_LENGTH) : "tự động")
                .append('\n');
        text.append("Thời gian: ").append(DATE_TIME.format(at.atZone(zone))).append('\n');
        int listed = 0;
        for (Map.Entry<String, Long> file : files.entrySet()) {
            if (listed++ == MAX_ITEMS) break;
            text.append("- ").append(truncate(file.getKey(), MAX_SHORT_FIELD_LENGTH)).append(" (").append(megabytes(file.getValue())).append(")\n");
        }
        if (files.size() > MAX_ITEMS) text.append("… và ").append(files.size() - MAX_ITEMS).append(" file khác\n");
        return truncate(text.toString().stripTrailing(), MAX_LENGTH);
    }

    private static String megabytes(Long bytes) {
        double megabytes = (bytes == null ? 0 : bytes) / 1024.0 / 1024.0;
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.ROOT);
        symbols.setDecimalSeparator(',');
        return new DecimalFormat(megabytes < 10 ? "0.0" : "0", symbols).format(megabytes) + " MB";
    }

    static String money(BigDecimal amount) {
        if (amount == null) return "0 ₫";
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.ROOT);
        symbols.setGroupingSeparator('.');
        symbols.setDecimalSeparator(',');
        return new DecimalFormat("#,##0.##", symbols).format(amount) + " ₫";
    }

    static String truncate(String value, int maxLength) {
        if (value == null) return "";
        return value.length() <= maxLength ? value : value.substring(0, maxLength - 1) + "…";
    }

    private static String itemName(OrderItem item) {
        StringBuilder name = new StringBuilder(item.productName() == null ? "Sản phẩm" : item.productName());
        if (hasText(item.variantName())) name.append(" - ").append(item.variantName().trim());
        // DEFAULT is the placeholder size of products sold without sizes.
        if (hasText(item.size()) && !"DEFAULT".equalsIgnoreCase(item.size().trim())) name.append(", size ").append(item.size().trim());
        return name.toString();
    }

    private static void line(StringBuilder text, String label, String value, int maxLength) {
        if (hasText(value)) text.append(label).append(": ").append(truncate(value.trim(), maxLength)).append('\n');
    }

    private static String time(Instant instant, ZoneId zone) {
        return TIME.format(instant.atZone(zone));
    }

    private static boolean isPositive(BigDecimal amount) {
        return amount != null && amount.signum() > 0;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
