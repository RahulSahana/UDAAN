package com.example.demoFde_01.crawl;

import java.time.Instant;
import java.util.List;

public record CrawlRunResult(
        Instant startedAt,
        Instant finishedAt,
        int discoveredCount,
        int newCount,
        int updatedCount,
        int unchangedCount,
        int duplicateCount,
        int removedCount,
        int failedCount,
        List<String> failedUrls,
        List<String> conflictWarnings
) {
}
