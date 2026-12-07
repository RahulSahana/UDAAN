package com.example.demoFde_01.crawl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@RequestMapping("/api/crawl")
public class CrawlController {

    private final String defaultTargetUrl;
    private final CrawlJobManager crawlJobManager;
    private final String expectedAdminKey;
    private final SitemapDiscoveryService sitemapDiscoveryService;

    public CrawlController(
            @Value("${app.crawl.target-url}") String defaultTargetUrl,
            CrawlJobManager crawlJobManager,
            @Value("${app.admin.api-key:}") String expectedAdminKey,
            SitemapDiscoveryService sitemapDiscoveryService
    ) {
        this.defaultTargetUrl = defaultTargetUrl;
        this.crawlJobManager = crawlJobManager;
        this.expectedAdminKey = expectedAdminKey;
        this.sitemapDiscoveryService = sitemapDiscoveryService;
    }

    @PostMapping("/run")
    public ResponseEntity<String> runCrawl(
            @RequestParam(required = false) String url,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Admin-Key", required = false) String providedKey
    ) {
        if (!isAuthorized(providedKey)) {
            return ResponseEntity.status(401).body("Unauthorized: invalid or missing X-Admin-Key");
        }
        String targetUrl = (url != null && !url.isBlank()) ? url.trim() : defaultTargetUrl;
        if (!sitemapDiscoveryService.isConfiguredTarget(targetUrl)) {
            return ResponseEntity.badRequest().body("URL host is not configured for crawling");
        }
        boolean started = crawlJobManager.triggerAsyncRefresh(targetUrl);
        if (!started) {
            return ResponseEntity.status(409).body("A crawl is already running");
        }
        return ResponseEntity.ok("Started crawl for: " + targetUrl);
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
