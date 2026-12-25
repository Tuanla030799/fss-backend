package com.fss.backend.shared.ordering;

import com.fss.backend.common.ApiException;
import com.fss.backend.common.ErrorCode;
import com.fss.backend.shared.mongo.MongoTransactionRunner;
import org.bson.Document;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Drag-and-drop ordering shared by the admin lists. {@code sortOrder} values are integers with gaps of {@link #STEP}:
 * moving a row normally writes only that row (the midpoint of its new neighbours); the whole list is renumbered only
 * when the neighbours leave no room, which is also how a list that was never ordered (every row 0) gets its first
 * values.
 *
 * <p>Only {@code sortOrder} is written: {@code updatedAt}/{@code updatedBy} stay untouched because reordering is not a
 * content change (the storefront sitemap uses {@code updatedAt} as lastmod).
 */
@Service
public class SortOrderService {
    public static final int STEP = 1000;
    /** Computed values stay inside this range, well within an int. */
    private static final long LIMIT = 2_000_000_000L;
    private static final String FIELD = "sortOrder";

    private final MongoTemplate mongo;
    private final MongoTransactionRunner transactions;

    public SortOrderService(MongoTemplate mongo, MongoTransactionRunner transactions) {
        this.mongo = mongo;
        this.transactions = transactions;
    }

    /**
     * Moves row {@code id} immediately before or after the anchor row. Must not be called inside another transaction:
     * it runs (and retries) its own.
     *
     * @throws ApiException 400 {@code VALIDATION_ERROR} unless exactly one anchor is given, or when the anchor is the
     *                      row itself or not a row of this list; 404 {@code notFoundCode} when {@code id} is not a
     *                      row of this list
     */
    public PositionResult move(SortableList list, UUID id, PositionRequest request, ErrorCode notFoundCode,
                               String notFoundMessage) {
        if (request == null || (request.beforeId() == null) == (request.afterId() == null)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "Exactly one of beforeId or afterId is required");
        }
        boolean before = request.beforeId() != null;
        UUID anchorId = before ? request.beforeId() : request.afterId();
        if (anchorId.equals(id)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "A row cannot be positioned relative to itself");
        }
        return transactions.inTransaction(() -> {
            List<Row> rows = load(list);
            int from = indexOf(rows, id);
            if (from < 0) throw ApiException.notFound(notFoundCode, notFoundMessage);
            Row moved = rows.remove(from);
            int anchor = indexOf(rows, anchorId);
            if (anchor < 0) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "beforeId/afterId is not a row of this list");
            }
            int to = before ? anchor : anchor + 1;
            // Already displayed at the requested position: nothing to write.
            if (to == from) return new PositionResult(id, (int) moved.value());

            Long gap = gapValue(rows, to);
            if (gap != null) {
                setSortOrder(list, id, gap.intValue());
                return new PositionResult(id, gap.intValue());
            }
            rows.add(to, moved);
            return new PositionResult(id, renumber(list, rows, id));
        });
    }

    /**
     * {@code sortOrder} of a new row when the request does not send one. A list that was never ordered (empty, or
     * every row has the same value) keeps that value, so its natural order (the list's tie-breakers) still applies;
     * otherwise the new row goes to the end.
     */
    public int forCreate(SortableList list, Integer requested) {
        if (requested != null) return requested;
        Query query = Query.query(list.scope().get());
        query.fields().include(FIELD);
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (Document doc : mongo.find(query, Document.class, collection(list))) {
            Long stored = sortOrder(doc);
            long value = stored == null ? 0 : stored;
            min = Math.min(min, value);
            max = Math.max(max, value);
        }
        if (min > max) return 0;
        long value = min == max ? min : max + STEP;
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
    }

    /**
     * Value strictly between the neighbours of insertion index {@code index}, or null when there is no room (the
     * neighbours tie or are adjacent, a row has no usable value, or the result would leave the allowed range).
     */
    private static Long gapValue(List<Row> rows, int index) {
        // Rows without a number sort first whatever the others hold, so no single value can position against them.
        if (rows.stream().anyMatch(row -> row.sortOrder() == null)) return null;
        Long above = index > 0 ? rows.get(index - 1).sortOrder() : null;
        Long below = index < rows.size() ? rows.get(index).sortOrder() : null;
        long value;
        if (above == null && below == null) return null;
        if (above == null) value = below - STEP;
        else if (below == null) value = above + STEP;
        else if (below - above >= 2) value = above + (below - above) / 2;
        else return null;
        return Math.abs(value) > LIMIT ? null : value;
    }

    /** Numbers {@code rows} (already in their final order) 1000, 2000, ... and returns the value of {@code movedId}. */
    private int renumber(SortableList list, List<Row> rows, UUID movedId) {
        BulkOperations bulk = mongo.bulkOps(BulkOperations.BulkMode.UNORDERED, collection(list));
        boolean changed = false;
        int movedValue = 0;
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            int value = (i + 1) * STEP;
            if (row.id().equals(movedId)) movedValue = value;
            if (row.sortOrder() == null || row.sortOrder() != value) {
                bulk.updateOne(byId(row.id()), Update.update(FIELD, value));
                changed = true;
            }
        }
        if (changed) bulk.execute();
        return movedValue;
    }

    private void setSortOrder(SortableList list, UUID id, int value) {
        mongo.updateFirst(byId(id), Update.update(FIELD, value), collection(list));
    }

    /** {@code _id} and {@code sortOrder} of every row of the list, in display order. */
    private List<Row> load(SortableList list) {
        Query query = Query.query(list.scope().get()).with(list.sort());
        query.fields().include(FIELD);
        List<Row> rows = new ArrayList<>();
        for (Document doc : mongo.find(query, Document.class, collection(list))) {
            rows.add(new Row(doc.get("_id", UUID.class), sortOrder(doc)));
        }
        return rows;
    }

    private String collection(SortableList list) {
        return mongo.getCollectionName(list.documentClass());
    }

    private static Query byId(UUID id) {
        return Query.query(Criteria.where("_id").is(id));
    }

    private static int indexOf(List<Row> rows, UUID id) {
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).id().equals(id)) return i;
        }
        return -1;
    }

    /** Stored value as a whole number; null when missing or not a whole number. */
    private static Long sortOrder(Document doc) {
        Object value = doc.get(FIELD);
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        if (value instanceof Double number && number == Math.rint(number) && Math.abs(number) <= LIMIT) return number.longValue();
        return null;
    }

    /** {@code sortOrder} is null when the stored field is missing or unusable; such a row counts as 0. */
    private record Row(UUID id, Long sortOrder) {
        long value() {
            return sortOrder == null ? 0 : sortOrder;
        }
    }
}
