package com.example.demoFde_01.aiTools;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class WebCrawlTool {

    private final VectorStore vectorStore;
    private final TokenTextSplitter textSplitter;

    public WebCrawlTool(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
        this.textSplitter = TokenTextSplitter.builder().build();
    }

    @Tool(description = """
            Crawls and indexes a given web page URL into the AU Small Finance Bank knowledge base.
            Call this tool whenever the user asks to crawl, index, scrape, learn from, or ingest a specific web URL.
            """)
    public String crawlUrl(
            @ToolParam(description = "The full web URL (starting with http or https) to crawl and index")
            String url
    ) {
        if (url == null || url.isBlank()) {
            return "CRAWL_FAILED: URL is empty.";
        }

        String targetUrl = url.trim();
        try {
            URI uri = URI.create(targetUrl);
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                return "CRAWL_FAILED: Only http and https URLs are supported.";
            }

            Document doc = Jsoup.connect(targetUrl)
                    .userAgent("Mozilla/5.0 (compatible; UDAAN-Bot/1.0)")
                    .timeout(15_000)
                    .followRedirects(true)
                    .get();

            doc.select("script, style, noscript, iframe, svg").remove();

            String rawTitle = doc.title();
            String pageTitle = !rawTitle.isBlank() ? rawTitle.trim() : targetUrl;

            Element contentRoot = doc.selectFirst("main, article");
            String bodyText = (contentRoot != null ? contentRoot.text() : doc.body().text())
                    .replaceAll("\\s+", " ")
                    .trim();

            if (bodyText.isBlank()) {
                return "CRAWL_FAILED: No readable text found at " + targetUrl;
            }

            Map<String, Object> baseMetadata = new HashMap<>();
            baseMetadata.put("title", pageTitle);
            baseMetadata.put("sourceUrl", targetUrl);
            baseMetadata.put("sourceType", "web");

            org.springframework.ai.document.Document rawDoc =
                    new org.springframework.ai.document.Document(bodyText, baseMetadata);

            List<org.springframework.ai.document.Document> splitDocs = textSplitter.apply(List.of(rawDoc));
            List<org.springframework.ai.document.Document> chunks = new ArrayList<>(splitDocs.size());

            String idPrefix = sha256Short(targetUrl);
            for (int i = 0; i < splitDocs.size(); i++) {
                org.springframework.ai.document.Document split = splitDocs.get(i);
                Map<String, Object> meta = new HashMap<>(baseMetadata);
                meta.putAll(split.getMetadata());
                meta.put("title", pageTitle);
                meta.put("sourceUrl", targetUrl);
                meta.put("chunkIndex", i);

                chunks.add(new org.springframework.ai.document.Document(
                        idPrefix + "#" + i,
                        split.getText(),
                        meta
                ));
            }

            vectorStore.add(chunks);
            return "CRAWL_SUCCESS: Indexed " + chunks.size() + " chunks from '" + pageTitle + "' (" + targetUrl + ").";
        } catch (Exception e) {
            return "CRAWL_FAILED: Could not crawl " + targetUrl + " (" + e.getMessage() + ")";
        }
    }

    private String sha256Short(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("web-");
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", hash[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
