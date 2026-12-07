package com.example.demoFde_01.crawl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.example.demoFde_01.knowledge.KnowledgeBaseService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class CrawlOrchestratorService {

    private static final List<String> CONFLICT_TOPICS = List.of(
            "interest", "fee", "charges", "minimum balance", "processing fee", "tenure", "limit"
    );
    private static final Pattern NUMBER_VALUE_PATTERN = Pattern.compile(
            "(?:₹|rs\\.?|inr|\\$)?\\s*\\d+(?:\\.\\d+)?\\s*%?"
    );

    private final SitemapDiscoveryService sitemapDiscoveryService;
    private final ContentExtractorService contentExtractorService;
    private final KnowledgeBaseService knowledgeBaseService;
    private final CrawlTrackingRepository trackingRepository;
    private final int maxPagesPerRun;

    public CrawlOrchestratorService(
            SitemapDiscoveryService sitemapDiscoveryService,
            ContentExtractorService contentExtractorService,
            KnowledgeBaseService knowledgeBaseService,
            CrawlTrackingRepository trackingRepository,
            @Value("${app.crawler.max-pages-per-run:3500}") int maxPagesPerRun
    ) {
        this.sitemapDiscoveryService = sitemapDiscoveryService;
        this.contentExtractorService = contentExtractorService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.trackingRepository = trackingRepository;
        this.maxPagesPerRun = maxPagesPerRun;
    }

    public CrawlRunResult runCrawl(String targetUrl) {
        if (targetUrl == null || targetUrl.isBlank()) {
            throw new IllegalArgumentException("Crawl target URL must not be blank");
        }

        String resolvedTargetUrl = targetUrl.trim();
        Instant startedAt = Instant.now();
        SitemapDiscoveryService.RobotsInfo robotsInfo = sitemapDiscoveryService.fetchRobotsInfo(resolvedTargetUrl);
        List<String> disallowedPrefixes = robotsInfo.disallowedPaths();

        List<DiscoveredUrl> initialUrls = sitemapDiscoveryService.discoverUrls(resolvedTargetUrl, robotsInfo);
        List<DiscoveredUrl> queue = new ArrayList<>();
        Set<String> queuedUrls = new HashSet<>();
        Set<String> discoveredUrls = new HashSet<>();

        for (DiscoveredUrl item : initialUrls) {
             targetUrl = effectiveUrl(item);
            if (!isOutdatedUrl(targetUrl)) {
                discoveredUrls.add(targetUrl);
            }
            if (!isOutdatedUrl(targetUrl) && queuedUrls.add(targetUrl)) {
                queue.add(item);
            }
        }

        int newCount = 0;
        int updatedCount = 0;
        int unchangedCount = 0;
        int duplicateCount = 0;
        int failedCount = 0;
        List<String> failedUrls = new ArrayList<>();
        Map<String, Map<String, Set<String>>> topicValuesByDoc = new LinkedHashMap<>();

        int processed = 0;
        for (int i = 0; i < queue.size() && processed < maxPagesPerRun; i++) {
            DiscoveredUrl target = queue.get(i);
             targetUrl = effectiveUrl(target);

            if (isOutdatedUrl(targetUrl)) {
                continue;
            }

            processed++;
            Instant now = Instant.now();
            ExtractedContent extracted = contentExtractorService.extract(target, disallowedPrefixes);

            if (!extracted.success()) {
                failedCount++;
                failedUrls.add(targetUrl);
                Optional<CrawlRecord> existing = trackingRepository.findByUrl(targetUrl);
                Instant prevChanged = existing.map(CrawlRecord::lastChangedAt).orElse(null);
                int prevChunks = existing.map(CrawlRecord::chunkCount).orElse(0);
                trackingRepository.upsert(new CrawlRecord(
                        targetUrl,
                        existing.map(CrawlRecord::contentHash).orElse(null),
                        existing.map(CrawlRecord::title).orElse(targetUrl),
                        CrawlStatus.FAILED,
                        now,
                        prevChanged,
                        prevChunks,
                        extracted.errorMessage()
                ));
                continue;
            }

            String finalUrl = extracted.sourceUrl();
            if (isOutdatedUrl(finalUrl)) {
                continue;
            }

            for (DiscoveredUrl pdfLink : extracted.discoveredPdfLinks()) {
                String pdfUrl = effectiveUrl(pdfLink);
                if (!isOutdatedUrl(pdfUrl) && queuedUrls.add(pdfUrl)) {
                    discoveredUrls.add(pdfUrl);
                    queue.add(pdfLink);
                }
            }

            String hash = sha256(extracted.text());
            Optional<CrawlRecord> existingOpt = trackingRepository.findByUrl(finalUrl);

            if (existingOpt.isPresent()
                    && existingOpt.get().status() == CrawlStatus.OK
                    && hash.equals(existingOpt.get().contentHash())) {
                unchangedCount++;
                trackingRepository.touchLastChecked(finalUrl, now);
                recordTopicValues(topicValuesByDoc, finalUrl, extracted.text());
                continue;
            }

            Optional<CrawlRecord> duplicateOwner = trackingRepository.findFirstOkByContentHash(hash);
            if (duplicateOwner.isPresent() && !duplicateOwner.get().url().equals(finalUrl)) {
                duplicateCount++;
                if (existingOpt.isPresent() && existingOpt.get().chunkCount() > 0) {
                    knowledgeBaseService.deleteChunksForUrl(finalUrl, existingOpt.get().chunkCount());
                }
                trackingRepository.upsert(new CrawlRecord(
                        finalUrl,
                        hash,
                        extracted.title(),
                        CrawlStatus.DUPLICATE,
                        now,
                        existingOpt.map(CrawlRecord::lastChangedAt).orElse(now),
                        0,
                        "Duplicate content of " + duplicateOwner.get().url()
                ));
                continue;
            }

            boolean wasPreviouslyIndexed = existingOpt.isPresent() && existingOpt.get().chunkCount() > 0;
            if (wasPreviouslyIndexed) {
                knowledgeBaseService.deleteChunksForUrl(finalUrl, existingOpt.get().chunkCount());
            }

            int addedChunks = knowledgeBaseService.ingestText(
                    extracted.text(),
                    finalUrl,
                    extracted.title(),
                    extracted.contentType()
            );

            if (addedChunks <= 0) {
                failedCount++;
                failedUrls.add(finalUrl);
                trackingRepository.upsert(new CrawlRecord(
                        finalUrl,
                        hash,
                        extracted.title(),
                        CrawlStatus.FAILED,
                        now,
                        existingOpt.map(CrawlRecord::lastChangedAt).orElse(null),
                        0,
                        "No chunks produced after splitting"
                ));
                continue;
            }

            if (existingOpt.isEmpty() || existingOpt.get().status() == CrawlStatus.REMOVED) {
                newCount++;
            } else {
                updatedCount++;
            }

            trackingRepository.upsert(new CrawlRecord(
                    finalUrl,
                    hash,
                    extracted.title(),
                    CrawlStatus.OK,
                    now,
                    now,
                    addedChunks,
                    null
            ));
            recordTopicValues(topicValuesByDoc, finalUrl, extracted.text());
        }

        int removedCount = 0;
        if (!discoveredUrls.isEmpty()) {
            Instant removedAt = Instant.now();
            for (CrawlRecord active : trackingRepository.findAllActive()) {
                if (!discoveredUrls.contains(active.url())) {
                    if (active.chunkCount() > 0) {
                        knowledgeBaseService.deleteChunksForUrl(active.url(), active.chunkCount());
                    }
                    trackingRepository.upsert(new CrawlRecord(
                            active.url(),
                            active.contentHash(),
                            active.title(),
                            CrawlStatus.REMOVED,
                            removedAt,
                            removedAt,
                            0,
                            "URL no longer present in discovered sitemap"
                    ));
                    removedCount++;
                }
            }
        }

        List<String> conflictWarnings = detectConflicts(topicValuesByDoc);

        return new CrawlRunResult(
                startedAt,
                Instant.now(),
                queue.size(),
                newCount,
                updatedCount,
                unchangedCount,
                duplicateCount,
                removedCount,
                failedCount,
                failedUrls,
                conflictWarnings
        );
    }

    private boolean isOutdatedUrl(String url) {
        return url != null && url.toLowerCase(Locale.ROOT).contains("/old/");
    }

    private String effectiveUrl(DiscoveredUrl item) {
        return (item.finalUrl() != null && !item.finalUrl().isBlank())
                ? item.finalUrl()
                : item.discoveredUrl();
    }

    private String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute SHA-256 hash", e);
        }
    }

    private void recordTopicValues(Map<String, Map<String, Set<String>>> store, String url, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        Map<String, Set<String>> docTopics = store.computeIfAbsent(url, k -> new HashMap<>());
        for (String topic : CONFLICT_TOPICS) {
            int idx = lower.indexOf(topic);
            while (idx >= 0) {
                int start = Math.max(0, idx - 40);
                int end = Math.min(lower.length(), idx + topic.length() + 60);
                String snippet = lower.substring(start, end);
                Matcher matcher = NUMBER_VALUE_PATTERN.matcher(snippet);
                while (matcher.find()) {
                    String val = matcher.group().trim();
                    if (!val.isBlank()) {
                        docTopics.computeIfAbsent(topic, k -> new HashSet<>()).add(val);
                    }
                }
                idx = lower.indexOf(topic, idx + topic.length());
            }
        }
    }

    private List<String> detectConflicts(Map<String, Map<String, Set<String>>> store) {
        List<String> warnings = new ArrayList<>();
        for (String topic : CONFLICT_TOPICS) {
            Map<String, Set<String>> urlToVals = new LinkedHashMap<>();
            for (var entry : store.entrySet()) {
                Set<String> vals = entry.getValue().get(topic);
                if (vals != null && !vals.isEmpty()) {
                    urlToVals.put(entry.getKey(), vals);
                }
            }
            if (urlToVals.size() > 1) {
                Set<String> distinctSingleValues = new HashSet<>();
                for (Set<String> vals : urlToVals.values()) {
                    distinctSingleValues.addAll(vals);
                }
                if (distinctSingleValues.size() > 1) {
                    warnings.add("Possible conflict on '" + topic + "' across "
                            + urlToVals.size() + " URLs: " + String.join(", ", urlToVals.keySet()));
                }
            }
        }
        return warnings;
    }
}
