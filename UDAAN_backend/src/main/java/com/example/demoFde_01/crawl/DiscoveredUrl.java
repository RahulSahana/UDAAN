package com.example.demoFde_01.crawl;

public record DiscoveredUrl(
        String discoveredUrl,
        String finalUrl,
        String contentType
) {
}
