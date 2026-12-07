package com.example.demoFde_01.crawl;

import java.time.Instant;

public record CrawlRecord(
        String url,
        String contentHash,
        String title,
        CrawlStatus status,
        Instant lastCheckedAt,
        Instant lastChangedAt,
        int chunkCount,
        String errorMessage
) {
}
