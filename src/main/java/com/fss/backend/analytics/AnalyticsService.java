package com.fss.backend.analytics;

import com.fss.backend.analytics.GoogleAnalyticsClient.GoogleAnalyticsException;
import com.fss.backend.analytics.GoogleAnalyticsClient.Row;
import com.fss.backend.analytics.TrafficReport.Daily;
import com.fss.backend.analytics.TrafficReport.Range;
import com.fss.backend.analytics.TrafficReport.TopPage;
import com.fss.backend.analytics.TrafficReport.Totals;
import com.fss.backend.common.ApiException;
import com.fss.backend.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Website traffic for the admin dashboard, read from GA4 and kept in memory for a few minutes. */
@Service
public class AnalyticsService {
    private static final Logger log = LoggerFactory.getLogger(AnalyticsService.class);

    private static final String PRODUCTS = "/products/";
    private static final String BLOGS = "/blogs/";
    private static final int TOP_PAGES = 10;
    /** Several paths can be the same page, so the ranking is done here over many more rows than it returns. */
    private static final int PAGE_ROWS = 500;
    private static final int MAX_CACHED_REPORTS = 8;
    private static final Totals NO_TRAFFIC = new Totals(0, 0, 0);

    private final GoogleAnalyticsClient client;
    private final AnalyticsRepository repository;
    private final ZoneId zone;
    private final Duration cacheTtl;

    /**
     * Last reports by {@code days}, least recently used dropped first. The lock is not held while calling Google: two
     * simultaneous misses both call it, which is cheaper than queueing request threads behind a slow answer.
     */
    private final Map<Integer, CachedReport> cache = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, CachedReport> eldest) {
            return size() > MAX_CACHED_REPORTS;
        }
    });

    private record CachedReport(TrafficReport report, Instant expiresAt) {}

    public AnalyticsService(GoogleAnalyticsClient client, AnalyticsRepository repository,
                            @Value("${app.time-zone:Asia/Ho_Chi_Minh}") String timeZone,
                            @Value("${app.analytics.cache-ttl}") Duration cacheTtl) {
        this.client = client;
        this.repository = repository;
        this.zone = ZoneId.of(timeZone);
        this.cacheTtl = cacheTtl;
    }

    /** The {@code days} calendar days ending today, in the shop's time zone. */
    public TrafficReport traffic(int days) {
        LocalDate to = LocalDate.now(zone);
        LocalDate from = to.minusDays(days - 1L);
        Range range = new Range(from.toString(), to.toString(), days);
        if (!client.isConfigured()) {
            return new TrafficReport(false, range, NO_TRAFFIC, NO_TRAFFIC, List.of(), List.of(), List.of(), now());
        }
        CachedReport cached = cache.get(days);
        // Comparing the range drops yesterday's report right after midnight.
        if (cached != null && Instant.now().isBefore(cached.expiresAt()) && cached.report().range().equals(range)) {
            return cached.report();
        }
        TrafficReport report = load(range, from, to);
        cache.put(days, new CachedReport(report, Instant.now().plus(cacheTtl)));
        return report;
    }

    private TrafficReport load(Range range, LocalDate from, LocalDate to) {
        List<List<Row>> reports;
        try {
            reports = client.batchRunReports(List.of(
                    totalsRequest(from, to),
                    totalsRequest(from.minusDays(range.days()), from.minusDays(1)),
                    request(from, to, List.of("screenPageViews", "totalUsers"), "date"),
                    pagesRequest(from, to, PRODUCTS),
                    pagesRequest(from, to, BLOGS)));
        } catch (GoogleAnalyticsException ex) {
            log.error("Could not read Google Analytics: {}", ex.getMessage());
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.ANALYTICS_UNAVAILABLE,
                    "Website statistics are temporarily unavailable, please retry");
        }
        return new TrafficReport(true, range, totals(reports.get(0)), totals(reports.get(1)),
                daily(from, to, reports.get(2)),
                topPages(PRODUCTS, reports.get(3), repository::productNames),
                topPages(BLOGS, reports.get(4), repository::blogTitles),
                now());
    }

    // ------------------------------------------------------------------ GA4 requests

    /** No dimension: Google counts each visitor once over the whole period. */
    private static Map<String, Object> totalsRequest(LocalDate from, LocalDate to) {
        return request(from, to, List.of("screenPageViews", "totalUsers", "sessions"), null);
    }

    private static Map<String, Object> pagesRequest(LocalDate from, LocalDate to, String prefix) {
        Map<String, Object> request = request(from, to, List.of("screenPageViews", "totalUsers"), "pagePath");
        request.put("dimensionFilter", Map.of("filter", Map.of("fieldName", "pagePath",
                "stringFilter", Map.of("matchType", "BEGINS_WITH", "value", prefix, "caseSensitive", true))));
        request.put("orderBys", List.of(Map.of("desc", true, "metric", Map.of("metricName", "screenPageViews"))));
        request.put("limit", String.valueOf(PAGE_ROWS));
        return request;
    }

    private static Map<String, Object> request(LocalDate from, LocalDate to, List<String> metrics, String dimension) {
        Map<String, Object> request = new HashMap<>();
        request.put("dateRanges", List.of(Map.of("startDate", from.toString(), "endDate", to.toString())));
        request.put("metrics", metrics.stream().map(name -> Map.of("name", name)).toList());
        if (dimension != null) {
            request.put("dimensions", List.of(Map.of("name", dimension)));
        }
        return request;
    }

    // ------------------------------------------------------------------ GA4 rows

    private static Totals totals(List<Row> rows) {
        return rows.isEmpty() ? NO_TRAFFIC : new Totals(metric(rows.get(0), 0), metric(rows.get(0), 1), metric(rows.get(0), 2));
    }

    /** Google leaves out the days without traffic; the chart needs all of them. */
    private static List<Daily> daily(LocalDate from, LocalDate to, List<Row> rows) {
        Map<String, Row> byDate = new HashMap<>();
        rows.forEach(row -> byDate.put(row.dimension(), row));
        return from.datesUntil(to.plusDays(1)).map(day -> {
            Row row = byDate.get(day.format(DateTimeFormatter.BASIC_ISO_DATE));
            return row == null ? new Daily(day.toString(), 0, 0) : new Daily(day.toString(), metric(row, 0), metric(row, 1));
        }).toList();
    }

    private static List<TopPage> topPages(String prefix, List<Row> rows, Function<Collection<String>, Map<String, String>> names) {
        // Views add up exactly. Visitors are approximate: someone who opened two spellings of a path is counted twice.
        Map<String, long[]> bySlug = new HashMap<>();
        for (Row row : rows) {
            String slug = slug(prefix, row.dimension());
            if (slug != null) {
                long[] sum = bySlug.computeIfAbsent(slug, key -> new long[2]);
                sum[0] += metric(row, 0);
                sum[1] += metric(row, 1);
            }
        }
        List<Map.Entry<String, long[]>> top = new ArrayList<>(bySlug.entrySet());
        top.sort(Comparator.comparingLong((Map.Entry<String, long[]> entry) -> entry.getValue()[0]).reversed()
                .thenComparing(Map.Entry::getKey));
        top = top.subList(0, Math.min(TOP_PAGES, top.size()));
        Map<String, String> nameBySlug = names.apply(top.stream().map(Map.Entry::getKey).toList());
        return top.stream().map(entry -> new TopPage(entry.getKey(), nameBySlug.get(entry.getKey()),
                prefix + UriUtils.encodePathSegment(entry.getKey(), StandardCharsets.UTF_8),
                entry.getValue()[0], entry.getValue()[1])).toList();
    }

    /** The slug of a detail page path; null for the listing itself and for deeper paths. */
    static String slug(String prefix, String path) {
        String decoded = path;
        try {
            decoded = UriUtils.decode(path, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            // Not valid percent-encoding: keep the path as Google recorded it.
        }
        if (!decoded.startsWith(prefix)) {
            return null;
        }
        String slug = decoded.substring(prefix.length()).replaceAll("^/+|/+$", "").trim();
        return slug.isEmpty() || slug.contains("/") ? null : slug;
    }

    private static long metric(Row row, int index) {
        return index < row.metrics().size() ? row.metrics().get(index) : 0;
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
