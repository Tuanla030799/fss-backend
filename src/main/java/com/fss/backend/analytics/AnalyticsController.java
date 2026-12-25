package com.fss.backend.analytics;

import com.fss.backend.common.ApiResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class AnalyticsController {
    private final AnalyticsService service;

    public AnalyticsController(AnalyticsService service) {
        this.service = service;
    }

    @GetMapping("/admin/analytics/traffic")
    public ApiResponse<TrafficReport> traffic(@RequestParam(defaultValue = "30") @Min(7) @Max(365) int days) {
        return ApiResponse.ok("OK", service.traffic(days));
    }
}
