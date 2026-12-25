package com.fss.backend.analytics;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Website traffic of the last {@code range.days} days, read from Google Analytics. Dates are {@code yyyy-MM-dd} in the
 * shop's time zone. {@code configured} is false (and every figure empty) when the GA4 settings are missing.
 */
public record TrafficReport(boolean configured, Range range, Totals totals, Totals previousTotals, List<Daily> daily,
                            List<TopPage> topProducts, List<TopPage> topBlogs, OffsetDateTime generatedAt) {
    public record Range(String from, String to, int days) {}

    /** {@code visitors} are distinct over the whole period, so they are not the sum of the daily visitors. */
    public record Totals(long views, long visitors, long sessions) {}

    public record Daily(String date, long views, long visitors) {}

    /** {@code name} is null when no product/blog post has this slug anymore. */
    public record TopPage(String slug, String name, String path, long views, long visitors) {}
}
