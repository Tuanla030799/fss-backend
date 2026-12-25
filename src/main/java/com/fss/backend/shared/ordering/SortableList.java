package com.fss.backend.shared.ordering;

import com.fss.backend.shared.mongo.MongoValues;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.query.Criteria;

import java.util.function.Supplier;

/**
 * A manually ordered list: the rows of one collection matched by {@code scope}, in the order of {@code sort}.
 * {@code sort} must be the sort of the repository's list query (it starts with {@code sortOrder} ascending), so rows
 * that share a {@code sortOrder} are positioned exactly as the admin sees them.
 *
 * @param scope a new {@link Criteria} per call, because {@code Criteria} is mutable
 */
public record SortableList(Class<?> documentClass, Supplier<Criteria> scope, Sort sort) {
    /** Every live (not soft-deleted) row of the collection is one list. */
    public static SortableList live(Class<?> documentClass, Sort sort) {
        return new SortableList(documentClass, MongoValues::live, sort);
    }
}
