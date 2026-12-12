package org.example.frontendservice.Controller;

import org.example.frontendservice.Service.BookInfoCache;
import org.example.frontendservice.Service.CacheMetrics;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CacheMetricsController {
    private final BookInfoCache cache;

    public CacheMetricsController(BookInfoCache cache) {
        this.cache = cache;
    }

    // Covered by InternalServiceAuth; read-only and process-local.
    @GetMapping("/internal/cache/metrics")
    public CacheMetrics.Snapshot metrics() {
        return cache.metricsSnapshot();
    }
}
