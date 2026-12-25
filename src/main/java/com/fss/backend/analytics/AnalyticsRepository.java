package com.fss.backend.analytics;

import com.fss.backend.catalog.product.ProductDocument;
import com.fss.backend.content.blog.BlogPostDocument;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import static com.fss.backend.shared.mongo.MongoValues.live;

/** Names of the pages found in the traffic figures, whatever their status: a hidden product keeps its past views. */
@Repository
public class AnalyticsRepository {
    private final MongoTemplate mongo;

    public AnalyticsRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    public Map<String, String> productNames(Collection<String> slugs) {
        return namesBySlug(ProductDocument.COLLECTION, "name", slugs);
    }

    public Map<String, String> blogTitles(Collection<String> slugs) {
        return namesBySlug(BlogPostDocument.COLLECTION, "title", slugs);
    }

    private Map<String, String> namesBySlug(String collection, String nameField, Collection<String> slugs) {
        Map<String, String> names = new HashMap<>();
        if (slugs.isEmpty()) {
            return names;
        }
        Query query = Query.query(live().and("slug").in(slugs));
        query.fields().include("slug", nameField).exclude("_id");
        mongo.find(query, Document.class, collection).forEach(doc -> names.put(doc.getString("slug"), doc.getString(nameField)));
        return names;
    }
}
