package com.example.demoFde_01.crawl;

import java.util.List;

public record ExtractedContent(
        String sourceUrl,
        String title,
        String contentType,
        String text,
        List<DiscoveredUrl> discoveredPdfLinks,
        boolean success,
        String errorMessage
) {
    public static ExtractedContent ok(
            String sourceUrl,
            String title,
            String contentType,
            String text,
            List<DiscoveredUrl> discoveredPdfLinks
    ) {
        return new ExtractedContent(sourceUrl, title, contentType, text, discoveredPdfLinks, true, null);
    }

    public static ExtractedContent failed(String sourceUrl, String contentType, String errorMessage) {
        return new ExtractedContent(sourceUrl, sourceUrl, contentType, null, List.of(), false, errorMessage);
    }
}
