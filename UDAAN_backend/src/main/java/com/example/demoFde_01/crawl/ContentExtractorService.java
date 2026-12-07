package com.example.demoFde_01.crawl;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

@Service
public class ContentExtractorService {

    private final HttpClient httpClient;
    private final SitemapDiscoveryService sitemapDiscoveryService;
    private final String userAgent;
    private final Duration requestTimeout;
    private final long delayMillis;
    private final int maxRetries;
    private final long retryBackoffMillis;
    private final Object rateLock = new Object();
    private long nextAllowedRequestAt = 0L;

    public ContentExtractorService(
            SitemapDiscoveryService sitemapDiscoveryService,
            @Value("${app.crawler.user-agent:UDAAN-AUBank-Crawler/1.0}") String userAgent,
            @Value("${app.crawler.connect-timeout-seconds:15}") int connectTimeoutSec,
            @Value("${app.crawler.request-timeout-seconds:20}") int requestTimeoutSec,
            @Value("${app.crawler.delay-millis:1000}") long delayMillis,
            @Value("${app.crawler.max-retries:2}") int maxRetries,
            @Value("${app.crawler.retry-backoff-millis:1500}") long retryBackoffMillis
    ) {
        this.sitemapDiscoveryService = sitemapDiscoveryService;
        this.userAgent = userAgent.trim();
        this.requestTimeout = Duration.ofSeconds(requestTimeoutSec);
        this.delayMillis = Math.max(0L, delayMillis);
        this.maxRetries = Math.max(0, maxRetries);
        this.retryBackoffMillis = Math.max(200L, retryBackoffMillis);
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(connectTimeoutSec))
                .build();
    }

    public ExtractedContent extract(DiscoveredUrl target, List<String> disallowedPrefixes) {
        String urlToFetch = (target.finalUrl() != null && !target.finalUrl().isBlank())
                ? target.finalUrl()
                : target.discoveredUrl();
        String contentType = target.contentType();

        try {
            HttpResponse<byte[]> response = fetchBytesWithRetry(urlToFetch);
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                return ExtractedContent.failed(urlToFetch, contentType, "HTTP status " + status);
            }

            String finalUrl = response.uri().toString();
            String rawContentType = response.headers().firstValue("Content-Type").orElse("");
            String respContentType = rawContentType.toLowerCase();
            boolean isPdf = "pdf".equalsIgnoreCase(contentType)
                    || respContentType.contains("application/pdf")
                    || finalUrl.toLowerCase().endsWith(".pdf");

            if (isPdf) {
                String pdfText = extractPdfTextInMemory(response.body());
                if (pdfText.isBlank()) {
                    return ExtractedContent.failed(finalUrl, "pdf", "No extractable text in PDF");
                }
                String title = deriveTitleFromUrl(finalUrl);
                return ExtractedContent.ok(finalUrl, title, "pdf", pdfText, List.of());
            }

            String html = new String(response.body(), resolveCharset(rawContentType));
            Document doc = Jsoup.parse(html, finalUrl);
            List<DiscoveredUrl> pdfLinks = sitemapDiscoveryService.collectPdfLinksFromHtml(
                    finalUrl, html, disallowedPrefixes
            );

            doc.select("nav, header, footer, script, style, noscript, svg, iframe, form").remove();

            String title = doc.title();
            if (title == null || title.isBlank()) {
                title = deriveTitleFromUrl(finalUrl);
            }

            String bodyText = doc.body() != null ? doc.body().wholeText() : doc.text();
            String cleanedText = normalizeWhitespace(bodyText);

            if (cleanedText.isBlank()) {
                return ExtractedContent.failed(finalUrl, "page", "Empty main text after stripping boilerplate");
            }

            return ExtractedContent.ok(finalUrl, title.trim(), "page", cleanedText, pdfLinks);
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            return ExtractedContent.failed(urlToFetch, contentType, msg);
        }
    }

    private HttpResponse<byte[]> fetchBytesWithRetry(String url) throws IOException, InterruptedException {
        int attempt = 0;
        while (true) {
            paceRequests();
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", userAgent)
                    .timeout(requestTimeout)
                    .GET()
                    .build();
            try {
                HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
                int code = response.statusCode();
                if ((code == 429 || code >= 500) && attempt < maxRetries) {
                    attempt++;
                    Thread.sleep(retryBackoffMillis * attempt);
                    continue;
                }
                return response;
            } catch (IOException ex) {
                if (attempt < maxRetries) {
                    attempt++;
                    Thread.sleep(retryBackoffMillis * attempt);
                    continue;
                }
                throw ex;
            }
        }
    }

    private void paceRequests() throws InterruptedException {
        if (delayMillis <= 0L) {
            return;
        }
        synchronized (rateLock) {
            long now = System.currentTimeMillis();
            if (now < nextAllowedRequestAt) {
                long sleepMs = nextAllowedRequestAt - now;
                nextAllowedRequestAt += delayMillis;
                Thread.sleep(sleepMs);
            } else {
                nextAllowedRequestAt = now + delayMillis;
            }
        }
    }

    private String extractPdfTextInMemory(byte[] pdfBytes) throws IOException {
        if (pdfBytes == null || pdfBytes.length == 0) {
            return "";
        }
        try (PDDocument document = Loader.loadPDF(pdfBytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            return normalizeWhitespace(stripper.getText(document));
        }
    }

    private String normalizeWhitespace(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[ \\t\\x0B\\f\\r]+", " ")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    private Charset resolveCharset(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String trimmed = part.trim();
                if (trimmed.toLowerCase().startsWith("charset=")) {
                    try {
                        return Charset.forName(trimmed.substring("charset=".length()).trim());
                    } catch (Exception ignored) {
                        break;
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private String deriveTitleFromUrl(String url) {
        try {
            String path = URI.create(url).getPath();
            if (path == null || path.isBlank() || "/".equals(path)) {
                return url;
            }
            String[] segments = path.split("/");
            String last = segments[segments.length - 1];
            return last.isBlank() ? url : last;
        } catch (Exception e) {
            return url;
        }
    }
}
