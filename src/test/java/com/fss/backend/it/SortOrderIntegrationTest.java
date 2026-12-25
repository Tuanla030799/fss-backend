package com.fss.backend.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fss.backend.common.ApiException;
import com.fss.backend.common.ErrorCode;
import com.fss.backend.shared.ordering.PositionRequest;
import com.fss.backend.shared.ordering.SortOrderService;
import com.fss.backend.shared.ordering.SortableList;
import com.fss.backend.support.TestImages;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Drag-and-drop ordering: {@code PUT /api/admin/<resource>/{id}/position} and the default {@code sortOrder} on
 * create/update. The database is shared with the other test classes, so the lists also hold their rows: assertions
 * are about the rows created here, or about the whole list before and after a move.
 */
class SortOrderIntegrationTest extends MongoIntegrationTest {
    private static final String SCRATCH = "it_sort_order_scratch";

    /** path under /api/admin, Mongo collection, code of the 404. */
    private record Resource(String path, String collection, String notFoundCode) {}

    private static final Resource BANNERS = new Resource("landing-banners", "landing_banners", "BANNER_NOT_FOUND");
    private static final Resource CATEGORIES = new Resource("categories", "categories", "CATEGORY_NOT_FOUND");
    private static final Resource BRANDS = new Resource("brands", "brands", "BRAND_NOT_FOUND");
    private static final Resource COLLECTIONS = new Resource("collections", "collections", "COLLECTION_NOT_FOUND");
    private static final Resource FAQS = new Resource("faqs", "faqs", "FAQ_NOT_FOUND");
    private static final Resource FEEDBACKS = new Resource("customer-feedbacks", "customer_feedbacks", "CUSTOMER_FEEDBACK_NOT_FOUND");
    private static final Resource SIZES = new Resource("sizes", "sizes", "SIZE_NOT_FOUND");
    private static final Resource COLORS = new Resource("colors", "colors", "COLOR_NOT_FOUND");
    private static final List<Resource> RESOURCES = List.of(BANNERS, CATEGORIES, BRANDS, COLLECTIONS, FAQS, FEEDBACKS, SIZES, COLORS);

    @Autowired
    private SortOrderService sortOrders;

    @Test
    void movingInsideANeverOrderedListNumbersItInTheDisplayedOrder() throws Exception {
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 4; i++) created.add(create(FAQS, 0));
        List<String> shown = adminOrder(FAQS);
        // The four rows tie on sortOrder 0: "displayed" is the order the admin sees, decided by the tie-breakers.
        List<String> displayed = shown.stream().filter(created::contains).toList();
        Map<String, Document> before = stored(FAQS, displayed);

        // Dropped between two rows that tie: the whole list gets numbered 1000, 2000, ... as displayed.
        String moved = displayed.get(3);
        JsonNode data = move(FAQS, moved, Map.of("beforeId", displayed.get(1)));

        List<String> expected = moveBefore(shown, moved, displayed.get(1));
        assertEquals(expected, adminOrder(FAQS), "every other row keeps its displayed position");
        for (int i = 0; i < expected.size(); i++) {
            assertEquals((i + 1) * 1000, sortOrder(FAQS, expected.get(i)), "row " + i);
        }
        assertEquals(moved, data.get("id").asText());
        assertEquals(sortOrder(FAQS, moved), data.get("sortOrder").asInt());
        assertEquals(List.of(displayed.get(0), moved, displayed.get(1), displayed.get(2)), mine(FAQS, created));
        // Reordering is not a content change.
        stored(FAQS, displayed).forEach((id, doc) -> {
            assertEquals(before.get(id).getDate("updatedAt"), doc.getDate("updatedAt"), "updatedAt of " + id);
            assertEquals(before.get(id).get("updatedBy"), doc.get("updatedBy"), "updatedBy of " + id);
        });

        // The list now has gaps: afterId writes the moved row only.
        Map<String, Integer> numbered = sortOrders(FAQS);
        data = move(FAQS, displayed.get(0), Map.of("afterId", displayed.get(2)));
        assertEquals(List.of(moved, displayed.get(1), displayed.get(2), displayed.get(0)), mine(FAQS, created));
        assertEquals(List.of(displayed.get(0)), changed(numbered, sortOrders(FAQS)));
        assertEquals(sortOrder(FAQS, displayed.get(0)), data.get("sortOrder").asInt());

        // An update without sortOrder keeps the position (FAQ documents hold a primitive int).
        int position = sortOrder(FAQS, moved);
        mvc.perform(admin(jsonBody(put("/api/admin/faqs/" + moved), Map.of("question", unique("Edited"), "answerHtml", "<p>B</p>"))))
                .andExpect(status().isOk());
        assertEquals(position, sortOrder(FAQS, moved));
        assertEquals("<p>B</p>", stored(FAQS, List.of(moved)).get(moved).getString("answerHtml"));
    }

    @Test
    void movesIntoAGapWriteOnlyTheMovedRow() throws Exception {
        // Four banners after everything else, 1000 apart.
        int base = sortOrders(BANNERS).values().stream().mapToInt(Integer::intValue).max().orElse(0) + 10_000;
        String a = create(BANNERS, base);
        String b = create(BANNERS, base + 1000);
        String c = create(BANNERS, base + 2000);
        String d = create(BANNERS, base + 3000);
        List<String> created = List.of(a, b, c, d);
        assertEquals(List.of(a, b, c, d), mine(BANNERS, created));
        Document aBefore = stored(BANNERS, List.of(a)).get(a);

        // afterId: the midpoint of the new neighbours.
        Map<String, Integer> before = sortOrders(BANNERS);
        JsonNode data = move(BANNERS, d, Map.of("afterId", a));
        assertEquals(base + 500, data.get("sortOrder").asInt());
        assertEquals(List.of(a, d, b, c), mine(BANNERS, created));
        assertEquals(List.of(d), changed(before, sortOrders(BANNERS)));

        // beforeId.
        before = sortOrders(BANNERS);
        data = move(BANNERS, c, Map.of("beforeId", d));
        assertEquals(base + 250, data.get("sortOrder").asInt());
        assertEquals(List.of(a, c, d, b), mine(BANNERS, created));
        assertEquals(List.of(c), changed(before, sortOrders(BANNERS)));

        // To the top of the list.
        before = sortOrders(BANNERS);
        String first = adminOrder(BANNERS).get(0);
        data = move(BANNERS, b, Map.of("beforeId", first));
        assertEquals(before.get(first) - 1000, data.get("sortOrder").asInt());
        assertEquals(b, adminOrder(BANNERS).get(0));
        assertEquals(List.of(b), changed(before, sortOrders(BANNERS)));

        // To the bottom of the list.
        before = sortOrders(BANNERS);
        List<String> shown = adminOrder(BANNERS);
        String last = shown.get(shown.size() - 1);
        assertNotEquals(a, last);
        data = move(BANNERS, a, Map.of("afterId", last));
        assertEquals(before.get(last) + 1000, data.get("sortOrder").asInt());
        shown = adminOrder(BANNERS);
        assertEquals(a, shown.get(shown.size() - 1));
        assertEquals(List.of(a), changed(before, sortOrders(BANNERS)));
        assertEquals(List.of(b, c, d, a), mine(BANNERS, created));

        // An explicit sortOrder on update is still honoured. It leaves no room between c and d (1 apart), so dropping a
        // row there renumbers the whole list in its final order.
        mvc.perform(admin(jsonBody(put("/api/admin/landing-banners/" + c), Map.of("title", "C", "sortOrder", base + 499))))
                .andExpect(status().isOk());
        assertEquals(base + 499, sortOrder(BANNERS, c));
        shown = adminOrder(BANNERS);
        data = move(BANNERS, a, Map.of("afterId", c));
        List<String> expected = moveBefore(shown, a, d);
        assertEquals(expected, adminOrder(BANNERS));
        for (int i = 0; i < expected.size(); i++) {
            assertEquals((i + 1) * 1000, sortOrder(BANNERS, expected.get(i)), "row " + i);
        }
        assertEquals(sortOrder(BANNERS, a), data.get("sortOrder").asInt());
        assertEquals(List.of(b, c, a, d), mine(BANNERS, created));

        // Three moves later the banner was never "updated".
        Document aAfter = stored(BANNERS, List.of(a)).get(a);
        assertEquals(aBefore.getDate("updatedAt"), aAfter.getDate("updatedAt"));
        assertEquals(aBefore.get("updatedBy"), aAfter.get("updatedBy"));
    }

    @Test
    void rejectsInvalidPositionRequests() throws Exception {
        String first = create(CATEGORIES, null);
        String second = create(CATEGORIES, null);
        String deleted = create(CATEGORIES, null);
        mvc.perform(admin(delete("/api/admin/categories/" + deleted))).andExpect(status().isOk());
        String brand = create(BRANDS, null);
        Map<String, Integer> before = sortOrders(CATEGORIES);
        String url = "/api/admin/categories/" + first + "/position";

        error(admin(jsonBody(put(url), Map.of("beforeId", second, "afterId", second))), 400, "VALIDATION_ERROR");
        error(admin(jsonBody(put(url), Map.of())), 400, "VALIDATION_ERROR");
        error(admin(jsonBody(put(url), Map.of("beforeId", first))), 400, "VALIDATION_ERROR");
        error(admin(jsonBody(put(url), Map.of("afterId", first))), 400, "VALIDATION_ERROR");
        error(admin(jsonBody(put(url), Map.of("beforeId", UUID.randomUUID().toString()))), 400, "VALIDATION_ERROR");
        error(admin(jsonBody(put(url), Map.of("afterId", deleted))), 400, "VALIDATION_ERROR");
        error(admin(jsonBody(put(url), Map.of("afterId", brand))), 400, "VALIDATION_ERROR");
        error(admin(jsonBody(put(url), Map.of("beforeId", "not-a-uuid"))), 400, "INVALID_REQUEST_BODY");
        error(admin(put(url)), 400, "INVALID_REQUEST_BODY");

        error(admin(jsonBody(put("/api/admin/categories/" + UUID.randomUUID() + "/position"), Map.of("beforeId", second))),
                404, "CATEGORY_NOT_FOUND");
        error(admin(jsonBody(put("/api/admin/categories/" + deleted + "/position"), Map.of("beforeId", second))),
                404, "CATEGORY_NOT_FOUND");
        error(admin(jsonBody(put("/api/admin/categories/not-a-uuid/position"), Map.of("beforeId", second))),
                400, "VALIDATION_ERROR");

        error(jsonBody(put(url), Map.of("beforeId", second)), 401, "AUTH_REQUIRED");
        assertEquals(before, sortOrders(CATEGORIES), "a rejected request changes nothing");
    }

    @Test
    void defaultSortOrderOnCreateAndUpdate() throws Exception {
        // A list that was never ordered (every row has the same value) keeps that value for new rows.
        mongo.updateMulti(new Query(Criteria.where("deleted").is(false)), Update.update("sortOrder", 7), BRANDS.collection());
        String tied = create(BRANDS, null);
        assertEquals(7, sortOrder(BRANDS, tied));
        assertEquals(7, sortOrder(BRANDS, create(BRANDS, null)));

        // An explicit value is honoured, and from then on new rows go to the end.
        String explicit = create(BRANDS, 9000);
        assertEquals(9000, sortOrder(BRANDS, explicit));
        String appended = create(BRANDS, null);
        assertEquals(10_000, sortOrder(BRANDS, appended));
        List<String> shown = adminOrder(BRANDS);
        assertEquals(appended, shown.get(shown.size() - 1));
        assertEquals(11_000, sortOrder(BRANDS, create(BRANDS, null)));

        // Update: no sortOrder keeps the position, a number replaces it.
        Date updatedAt = stored(BRANDS, List.of(explicit)).get(explicit).getDate("updatedAt");
        Thread.sleep(5);
        String renamed = unique("Renamed");
        mvc.perform(admin(jsonBody(put("/api/admin/brands/" + explicit), Map.of("name", renamed)))).andExpect(status().isOk());
        Document doc = stored(BRANDS, List.of(explicit)).get(explicit);
        assertEquals(9000, doc.getInteger("sortOrder"));
        assertEquals(renamed, doc.getString("name"));
        assertTrue(doc.getDate("updatedAt").after(updatedAt), "a content update still bumps updatedAt");
        mvc.perform(admin(jsonBody(put("/api/admin/brands/" + explicit), Map.of("name", renamed, "sortOrder", 42))))
                .andExpect(status().isOk());
        assertEquals(42, sortOrder(BRANDS, explicit));
        assertEquals(42, body(mvc.perform(admin(get("/api/admin/brands/" + explicit))).andExpect(status().isOk()).andReturn())
                .get("data").get("sortOrder").asInt());
    }

    @Test
    void everySortableResourceCanBeReordered() throws Exception {
        for (Resource resource : RESOURCES) {
            String label = resource.path();
            String x = create(resource, null);
            String y = create(resource, null);
            List<String> created = List.of(x, y);
            List<String> shown = mine(resource, created);
            String first = shown.get(0);
            String second = shown.get(1);
            Document before = stored(resource, List.of(second)).get(second);

            JsonNode data = move(resource, second, Map.of("beforeId", first));
            assertEquals(List.of(second, first), mine(resource, created), label);
            assertEquals(second, data.get("id").asText(), label);
            assertEquals(sortOrder(resource, second), data.get("sortOrder").asInt(), label);

            data = move(resource, second, Map.of("afterId", first));
            assertEquals(List.of(first, second), mine(resource, created), label);
            assertEquals(sortOrder(resource, second), data.get("sortOrder").asInt(), label);
            assertEquals(before.getDate("updatedAt"), stored(resource, List.of(second)).get(second).getDate("updatedAt"), label);

            // Without sortOrder, an update keeps the position the row was dragged to.
            int position = sortOrder(resource, second);
            mvc.perform(admin(jsonBody(put("/api/admin/" + resource.path() + "/" + second), body(resource))))
                    .andExpect(status().isOk());
            assertEquals(position, sortOrder(resource, second), label);

            String missing = "/api/admin/" + resource.path() + "/" + UUID.randomUUID() + "/position";
            error(admin(jsonBody(put(missing), Map.of("beforeId", first))), 404, resource.notFoundCode());
            error(jsonBody(put("/api/admin/" + resource.path() + "/" + second + "/position"), Map.of("beforeId", first)),
                    401, "AUTH_REQUIRED");
        }
    }

    /** Edge cases on a list no other test writes to (its own collection, scoped by {@code group}). */
    @Test
    void orderingRulesOnAnIsolatedList() {
        String group = unique("group");
        SortableList list = new SortableList(ScratchRow.class,
                () -> Criteria.where("deleted").is(false).and("group").is(group),
                Sort.by(Sort.Order.asc("sortOrder"), Sort.Order.asc("seq")));

        assertEquals(0, sortOrders.forCreate(list, null), "empty list");
        assertEquals(-3, sortOrders.forCreate(list, -3), "explicit value");

        // Rows without a sortOrder count as 0 and are displayed first.
        UUID a = scratch(group, 1, null);
        UUID b = scratch(group, 2, null);
        UUID c = scratch(group, 3, 0);
        UUID otherList = scratch(unique("group"), 1, 0);
        assertEquals(0, sortOrders.forCreate(list, null), "every row counts as 0");

        // No number can be placed before a row that has none: the list is numbered instead.
        assertEquals(1000, move(list, c, a, null));
        assertEquals(List.of(1000, 2000, 3000), scratchOrders(c, a, b));
        assertEquals(4000, sortOrders.forCreate(list, null), "ordered list: new rows go to the end");

        // Already at the requested position: nothing is written.
        assertEquals(2000, move(list, a, null, c));
        assertEquals(2000, move(list, a, b, null));
        assertEquals(List.of(1000, 2000, 3000), scratchOrders(c, a, b));

        // Ends of the list, negative values included.
        assertEquals(0, move(list, b, c, null));
        assertEquals(-1000, move(list, a, b, null));
        assertEquals(List.of(-1000, 0, 1000), scratchOrders(a, b, c));
        // Midpoints round down; adjacent values leave no room.
        setScratch(c, 3);
        assertEquals(1, move(list, a, null, b));
        assertEquals(2, move(list, b, null, a));
        assertEquals(List.of(1, 2, 3), scratchOrders(a, b, c));
        assertEquals(2000, move(list, c, b, null));
        assertEquals(List.of(1000, 2000, 3000), scratchOrders(a, c, b));

        // A value that would leave the allowed range renumbers the list.
        setScratch(b, 1_999_999_500);
        assertEquals(3000, move(list, a, null, b));
        assertEquals(List.of(1000, 2000, 3000), scratchOrders(c, b, a));
        setScratch(c, -1_999_999_500);
        assertEquals(1000, move(list, a, c, null));
        assertEquals(List.of(1000, 2000, 3000), scratchOrders(a, c, b));

        // Rows of another list, soft-deleted rows and unknown ids are not part of the list.
        assertEquals(ErrorCode.VALIDATION_ERROR, moveError(list, a, otherList, HttpStatus.BAD_REQUEST));
        mongo.updateFirst(Query.query(Criteria.where("_id").is(b)), Update.update("deleted", true), SCRATCH);
        assertEquals(ErrorCode.VALIDATION_ERROR, moveError(list, a, b, HttpStatus.BAD_REQUEST));
        assertEquals(ErrorCode.FAQ_NOT_FOUND, moveError(list, b, a, HttpStatus.NOT_FOUND));
        assertEquals(ErrorCode.FAQ_NOT_FOUND, moveError(list, otherList, a, HttpStatus.NOT_FOUND));
        assertEquals(List.of(1000, 2000, 3000), scratchOrders(a, c, b));
    }

    @org.springframework.data.mongodb.core.mapping.Document(SCRATCH)
    record ScratchRow(@Id UUID id) {}

    private UUID scratch(String group, int seq, Integer sortOrder) {
        UUID id = UUID.randomUUID();
        Document doc = new Document("_id", id).append("group", group).append("seq", seq).append("deleted", false);
        if (sortOrder != null) doc.append("sortOrder", sortOrder);
        mongo.insert(doc, SCRATCH);
        return id;
    }

    private void setScratch(UUID id, int sortOrder) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)), Update.update("sortOrder", sortOrder), SCRATCH);
    }

    private List<Integer> scratchOrders(UUID... ids) {
        List<Integer> values = new ArrayList<>();
        for (UUID id : ids) {
            values.add(mongo.findOne(Query.query(Criteria.where("_id").is(id)), Document.class, SCRATCH).getInteger("sortOrder"));
        }
        return values;
    }

    private int move(SortableList list, UUID id, UUID beforeId, UUID afterId) {
        return sortOrders.move(list, id, new PositionRequest(beforeId, afterId), ErrorCode.FAQ_NOT_FOUND, "Not found").sortOrder();
    }

    private ErrorCode moveError(SortableList list, UUID id, UUID beforeId, HttpStatus expectedStatus) {
        ApiException error = assertThrows(ApiException.class, () -> move(list, id, beforeId, null));
        assertEquals(expectedStatus, error.status());
        return error.code();
    }

    private Map<String, Object> body(Resource resource) throws Exception {
        return switch (resource.path()) {
            case "landing-banners" -> Map.of("title", unique("Banner"));
            case "categories" -> Map.of("name", unique("Cat"));
            case "brands" -> Map.of("name", unique("Brand"));
            case "collections" -> Map.of("name", unique("Collection"));
            case "faqs" -> Map.of("question", unique("Question"), "answerHtml", "<p>A</p>");
            case "customer-feedbacks" -> Map.of("fileId",
                    uploadImage(TestImages.png(30, 30, false), "feedback.png").get("fileId").asText());
            case "sizes" -> Map.of("value", unique("S"));
            case "colors" -> Map.of("name", unique("Color"));
            default -> throw new IllegalArgumentException(resource.path());
        };
    }

    private String create(Resource resource, Integer sortOrder) throws Exception {
        Map<String, Object> body = new HashMap<>(body(resource));
        if (sortOrder != null) body.put("sortOrder", sortOrder);
        return body(mvc.perform(admin(jsonBody(post("/api/admin/" + resource.path()), body)))
                .andExpect(status().isOk()).andReturn()).get("data").get("id").asText();
    }

    private JsonNode move(Resource resource, String id, Map<String, String> position) throws Exception {
        JsonNode body = body(mvc.perform(admin(jsonBody(put("/api/admin/" + resource.path() + "/" + id + "/position"), position)))
                .andExpect(status().isOk()).andReturn());
        assertTrue(body.get("success").asBoolean(), body.toString());
        assertEquals("Updated", body.get("message").asText());
        return body.get("data");
    }

    /** Ids of the whole admin list, in the order the admin sees them (all pages). */
    private List<String> adminOrder(Resource resource) throws Exception {
        List<String> ids = new ArrayList<>();
        for (int page = 1; ; page++) {
            JsonNode data = body(mvc.perform(admin(get("/api/admin/" + resource.path() + "?limit=100&page=" + page)))
                    .andExpect(status().isOk()).andReturn()).get("data");
            data.get("items").forEach(item -> ids.add(item.get("id").asText()));
            if (page >= data.get("totalPages").asInt()) return ids;
        }
    }

    /** The given rows in the order the admin list shows them. */
    private List<String> mine(Resource resource, List<String> ids) throws Exception {
        return adminOrder(resource).stream().filter(ids::contains).toList();
    }

    private static List<String> moveBefore(List<String> order, String moved, String anchor) {
        List<String> result = new ArrayList<>(order);
        result.remove(moved);
        result.add(result.indexOf(anchor), moved);
        return result;
    }

    private Map<String, Document> stored(Resource resource, List<String> ids) {
        Map<String, Document> docs = new LinkedHashMap<>();
        for (String id : ids) {
            docs.put(id, mongo.findOne(Query.query(Criteria.where("_id").is(UUID.fromString(id))), Document.class,
                    resource.collection()));
        }
        return docs;
    }

    private int sortOrder(Resource resource, String id) {
        return stored(resource, List.of(id)).get(id).getInteger("sortOrder");
    }

    /** sortOrder of every live row of the collection, by id. */
    private Map<String, Integer> sortOrders(Resource resource) {
        Map<String, Integer> values = new HashMap<>();
        for (Document doc : mongo.find(new Query(Criteria.where("deleted").is(false)), Document.class, resource.collection())) {
            values.put(doc.get("_id", UUID.class).toString(), doc.getInteger("sortOrder"));
        }
        return values;
    }

    private static List<String> changed(Map<String, Integer> before, Map<String, Integer> after) {
        assertEquals(before.keySet(), after.keySet());
        return before.keySet().stream().filter(id -> !before.get(id).equals(after.get(id))).toList();
    }

    private void error(MockHttpServletRequestBuilder request, int status, String code) throws Exception {
        JsonNode body = body(mvc.perform(request).andExpect(status().is(status)).andReturn());
        assertFalse(body.get("success").asBoolean(), body.toString());
        assertEquals(code, body.get("code").asText(), body.toString());
    }
}
