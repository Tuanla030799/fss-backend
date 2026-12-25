package com.fss.backend.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The default configuration: no GA4 settings. */
class AnalyticsNotConfiguredIntegrationTest extends MongoIntegrationTest {
    private static final String URL = "/api/admin/analytics/traffic";

    @Test
    void answersAnEmptyReportWithTheRange() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        JsonNode data = body(mvc.perform(admin(get(URL))).andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true)).andReturn()).get("data");

        assertFalse(data.get("configured").asBoolean());
        assertEquals(json.readTree("{\"from\":\"" + today.minusDays(29) + "\",\"to\":\"" + today + "\",\"days\":30}"), data.get("range"));
        JsonNode zero = json.readTree("{\"views\":0,\"visitors\":0,\"sessions\":0}");
        assertEquals(zero, data.get("totals"));
        assertEquals(zero, data.get("previousTotals"));
        for (String list : List.of("daily", "topProducts", "topBlogs")) {
            assertTrue(data.get(list).isArray() && data.get(list).isEmpty(), list);
        }
        assertTrue(data.get("generatedAt").asText().endsWith("Z"));
    }

    @Test
    void requiresAnAdminAndAValidNumberOfDays() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        for (String days : List.of("6", "366", "0", "-1", "abc")) {
            mvc.perform(admin(get(URL + "?days=" + days))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        for (String days : List.of("7", "365")) {
            mvc.perform(admin(get(URL + "?days=" + days))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.range.days").value(Integer.parseInt(days)));
        }
    }
}
