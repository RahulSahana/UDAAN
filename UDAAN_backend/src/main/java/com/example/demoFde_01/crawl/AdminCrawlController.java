package com.example.demoFde_01.crawl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/crawl")
public class AdminCrawlController {

    private final CrawlJobManager crawlJobManager;
    private final CrawlTrackingRepository trackingRepository;
    private final String expectedAdminKey;
    private final String defaultTargetUrl;
    private final SitemapDiscoveryService sitemapDiscoveryService;

    public AdminCrawlController(
            CrawlJobManager crawlJobManager,
            CrawlTrackingRepository trackingRepository,
            @Value("${app.admin.api-key:}") String expectedAdminKey,
            @Value("${app.crawl.target-url}") String defaultTargetUrl,
            SitemapDiscoveryService sitemapDiscoveryService
    ) {
        this.crawlJobManager = crawlJobManager;
        this.trackingRepository = trackingRepository;
        this.expectedAdminKey = expectedAdminKey;
        this.defaultTargetUrl = defaultTargetUrl;
        this.sitemapDiscoveryService = sitemapDiscoveryService;
    }

    @PostMapping("/refresh")
    public ResponseEntity<?> refreshNow(
            @RequestHeader(value = "X-Admin-Key", required = false) String providedKey,
            @RequestParam(value = "url", required = false) String url
    ) {
        if (!isAuthorized(providedKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Unauthorized: invalid or missing X-Admin-Key"));
        }

        String targetUrl = (url != null && !url.isBlank()) ? url.trim() : defaultTargetUrl;
        if (!sitemapDiscoveryService.isConfiguredTarget(targetUrl)) {
            return ResponseEntity.badRequest().body(Map.of("error", "URL host is not configured for crawling"));
        }
        boolean started = crawlJobManager.triggerAsyncRefresh(targetUrl);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("started", started);
        body.put("running", crawlJobManager.isRunning());
        body.put("message", started ? "Crawl refresh started" : "A crawl is already running");
        body.put("targetUrl", targetUrl);
        return ResponseEntity.status(started ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT).body(body);
    }

    @GetMapping("/status")
    public ResponseEntity<?> status(
            @RequestHeader(value = "X-Admin-Key", required = false) String providedKey
    ) {
        if (!isAuthorized(providedKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Unauthorized: invalid or missing X-Admin-Key"));
        }

        CrawlRunResult latest = crawlJobManager.getLastResult();
        List<String> failedUrls = trackingRepository.findByStatus(CrawlStatus.FAILED)
                .stream()
                .map(CrawlRecord::url)
                .toList();

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("new", latest != null ? latest.newCount() : 0);
        counts.put("updated", latest != null ? latest.updatedCount() : 0);
        counts.put("unchanged", latest != null ? latest.unchangedCount() : 0);
        counts.put("duplicate", latest != null ? latest.duplicateCount() : 0);
        counts.put("removed", latest != null ? latest.removedCount() : 0);
        counts.put("failed", failedUrls.size());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("running", crawlJobManager.isRunning());
        body.put("lastSuccessfulUpdate", crawlJobManager.getLastSuccessfulRunAt());
        body.put("lastError", crawlJobManager.getLastError());
        body.put("counts", counts);
        body.put("failedUrls", failedUrls);
        body.put("conflicts", latest != null ? latest.conflictWarnings() : List.of());

        return ResponseEntity.ok(body);
    }

    private boolean isAuthorized(String providedKey) {
        if (expectedAdminKey == null || expectedAdminKey.isBlank() || providedKey == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedAdminKey.getBytes(StandardCharsets.UTF_8),
                providedKey.getBytes(StandardCharsets.UTF_8)
        );
    }
}
