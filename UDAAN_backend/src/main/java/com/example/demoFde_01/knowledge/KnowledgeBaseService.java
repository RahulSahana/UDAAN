package com.example.demoFde_01.knowledge;

import jakarta.annotation.PostConstruct;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Service
public class KnowledgeBaseService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseService.class);
    private static final int DEFAULT_CHUNK_SIZE = 300;
    private static final int FALLBACK_CHAR_LIMIT = 1000;

    private final VectorStore vectorStore;
    private final TokenTextSplitter splitter;

    @Value("${app.rag.ingest-on-startup:false}")
    private boolean ingestOnStartup;

    @Value("classpath*:knowledge/*.pdf")
    private Resource[] policyFiles;

    public KnowledgeBaseService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
        this.splitter = TokenTextSplitter.builder()
                .withChunkSize(DEFAULT_CHUNK_SIZE)
                .build();
    }

    @PostConstruct
    public void onStartup() {
        int fileCount = (policyFiles != null) ? policyFiles.length : 0;
        log.info("KnowledgeBaseService startup: ingestOnStartup={}, PDF files found={}", ingestOnStartup, fileCount);
        if (ingestOnStartup && fileCount > 0) {
            int total = ingestClasspathPdfs();
            log.info("KnowledgeBaseService startup ingestion complete: total chunks upserted={}", total);
        }
    }

    public int ingestClasspathPdfs() {
        if (policyFiles == null || policyFiles.length == 0) {
            return 0;
        }
        int totalChunks = 0;
        for (Resource resource : policyFiles) {
            if (resource == null || !resource.exists()) {
                continue;
            }
            String filename = resource.getFilename() != null ? resource.getFilename() : "classpath-pdf";
            try {
                List<Document> pages = extractPdfPages(resource, filename);
                int totalChars = pages.stream()
                        .mapToInt(d -> d.getText() == null ? 0 : d.getText().trim().length())
                        .sum();
                log.info("PDF '{}' pages={}, extractedTrimmedChars={}", filename, pages.size(), totalChars);
                int added = ingestDocuments(pages, "classpath://knowledge/" + filename, filename, "pdf");
                log.info("Ingested PDF '{}' -> {} chunks", filename, added);
                totalChunks += added;
            } catch (Exception e) {
                log.error("Failed to ingest PDF '{}': {}", filename, e.getMessage(), e);
            }
        }
        return totalChunks;
    }

    public int ingestText(String text, String sourceUrl, String title, String contentType) {
        if (text == null || text.isBlank() || sourceUrl == null || sourceUrl.isBlank()) {
            return 0;
        }
        return ingestDocuments(List.of(new Document(text)), sourceUrl, title, contentType);
    }

    public int ingestDocuments(List<Document> rawDocs, String sourceUrl, String title, String contentType) {
        if (rawDocs == null || rawDocs.isEmpty() || sourceUrl == null || sourceUrl.isBlank()) {
            return 0;
        }

        List<Document> nonEmptyDocs = rawDocs.stream()
                .filter(d -> d != null && d.getText() != null && !d.getText().isBlank())
                .toList();
        if (nonEmptyDocs.isEmpty()) {
            log.warn("No extractable text found in {} documents for '{}'", rawDocs.size(), sourceUrl);
            return 0;
        }

        List<Document> splitDocs = splitter.apply(nonEmptyDocs);
        if (splitDocs == null || splitDocs.isEmpty()) {
            splitDocs = splitByCharacterFallback(nonEmptyDocs);
        }

        String normalizedType = "pdf".equalsIgnoreCase(contentType) ? "pdf" : "page";
        String resolvedTitle = (title == null || title.isBlank()) ? sourceUrl : title.trim();
        String crawledAt = Instant.now().toString();
        String urlPrefix = buildChunkIdPrefix(sourceUrl);

        List<Document> chunksToAdd = new ArrayList<>(splitDocs.size());
        int chunkCounter = 0;

        for (Document doc : splitDocs) {
            String chunkText = doc.getText();
            if (chunkText == null || chunkText.isBlank()) {
                continue;
            }

            Map<String, Object> metadata = new HashMap<>();
            if (doc.getMetadata() != null) {
                metadata.putAll(doc.getMetadata());
            }
            metadata.put("sourceUrl", sourceUrl);
            metadata.put("title", resolvedTitle);
            metadata.put("contentType", normalizedType);
            metadata.put("lastCrawledAt", crawledAt);
            metadata.put("chunkIndex", chunkCounter);

            chunksToAdd.add(new Document(urlPrefix + "#" + chunkCounter, chunkText, metadata));
            chunkCounter++;
        }

        if (chunksToAdd.isEmpty()) {
            return 0;
        }

        try {
            vectorStore.add(chunksToAdd);
            return chunksToAdd.size();
        } catch (Exception e) {
            log.error("Failed to upsert {} chunks for '{}' into VectorStore: {}",
                    chunksToAdd.size(), sourceUrl, e.getMessage(), e);
            return 0;
        }
    }

    private List<Document> extractPdfPages(Resource resource, String filename) throws Exception {
        List<Document> pages = new ArrayList<>();
        try (InputStream in = resource.getInputStream();
             PDDocument pdf = Loader.loadPDF(in.readAllBytes())) {
            int pageCount = pdf.getNumberOfPages();
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);

            int nonEmptyPages = 0;
            for (int page = 1; page <= pageCount; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(pdf);
                String cleaned = text == null ? "" : text.trim();
                if (!cleaned.isEmpty()) {
                    nonEmptyPages++;
                    Map<String, Object> metadata = new HashMap<>();
                    metadata.put("source", filename);
                    metadata.put("page_number", page);
                    metadata.put("total_pages", pageCount);
                    pages.add(new Document(cleaned, metadata));
                }
            }
            log.debug("PDFBox '{}': totalPages={}, nonEmptyPages={}", filename, pageCount, nonEmptyPages);
        }
        return pages;
    }

    private List<Document> splitByCharacterFallback(List<Document> docs) {
        List<Document> fallbackDocs = new ArrayList<>();
        for (Document doc : docs) {
            String text = doc.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            String normalized = text.trim();
            for (int start = 0; start < normalized.length(); start += FALLBACK_CHAR_LIMIT) {
                int end = Math.min(normalized.length(), start + FALLBACK_CHAR_LIMIT);
                String part = normalized.substring(start, end).trim();
                if (!part.isEmpty()) {
                    Map<String, Object> meta = doc.getMetadata() != null
                            ? new HashMap<>(doc.getMetadata())
                            : new HashMap<>();
                    fallbackDocs.add(new Document(part, meta));
                }
            }
        }
        return fallbackDocs;
    }

    public void deleteChunksForUrl(String sourceUrl, int previousChunkCount) {
        if (sourceUrl == null || sourceUrl.isBlank() || previousChunkCount <= 0) {
            return;
        }
        String urlPrefix = buildChunkIdPrefix(sourceUrl);
        List<String> idsToDelete = new ArrayList<>(previousChunkCount);
        for (int i = 0; i < previousChunkCount; i++) {
            idsToDelete.add(urlPrefix + "#" + i);
        }
        vectorStore.delete(idsToDelete);
    }

    public String buildChunkIdPrefix(String sourceUrl) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sourceUrl.trim().getBytes(StandardCharsets.UTF_8));
            return "doc-" + HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute chunk ID prefix", e);
        }
    }
}
