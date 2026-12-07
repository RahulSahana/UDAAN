package com.example.demoFde_01.crawl;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class CrawlJobManager {

    private final CrawlOrchestratorService orchestratorService;
    private final String defaultTargetUrl;
    private final boolean runOnStartup;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<Instant> lastSuccessfulRunAt = new AtomicReference<>(null);
    private final AtomicReference<CrawlRunResult> lastResult = new AtomicReference<>(null);
    private final AtomicReference<String> lastError = new AtomicReference<>(null);

    public CrawlJobManager(
            CrawlOrchestratorService orchestratorService,
            @Value("${app.crawl.target-url}") String defaultTargetUrl,
            @Value("${app.crawler.run-on-startup:false}") boolean runOnStartup
    ) {
        this.orchestratorService = orchestratorService;
        this.defaultTargetUrl = defaultTargetUrl;
        this.runOnStartup = runOnStartup;
    }

    @PostConstruct
    public void onStartup() {
        if (runOnStartup) {
            triggerAsyncRefresh(defaultTargetUrl);
        }
    }

    @Scheduled(fixedRateString = "${app.crawler.schedule-fixed-rate-ms:86400000}")
    public void scheduledRefresh() {
        executeCrawl(defaultTargetUrl);
    }

    public boolean triggerAsyncRefresh(String targetUrl) {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        CompletableFuture.runAsync(() -> runLockedCrawl(targetUrl));
        return true;
    }

    public CrawlRunResult executeCrawl(String targetUrl) {
        if (!running.compareAndSet(false, true)) {
            return lastResult.get();
        }
        return runLockedCrawl(targetUrl);
    }

    private CrawlRunResult runLockedCrawl(String targetUrl) {
        try {
            lastError.set(null);
            CrawlRunResult result = orchestratorService.runCrawl(targetUrl);
            lastResult.set(result);
            if (result != null && result.finishedAt() != null && result.failedCount() == 0) {
                lastSuccessfulRunAt.set(result.finishedAt());
            }
            return result;
        } catch (Exception ex) {
            lastError.set(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            return lastResult.get();
        } finally {
            running.set(false);
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public Instant getLastSuccessfulRunAt() {
        return lastSuccessfulRunAt.get();
    }

    public CrawlRunResult getLastResult() {
        return lastResult.get();
    }

    public String getLastError() {
        return lastError.get();
    }
}
