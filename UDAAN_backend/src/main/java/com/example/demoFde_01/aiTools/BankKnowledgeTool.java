package com.example.demoFde_01.aiTools;

import io.pinecone.clients.Pinecone;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class BankKnowledgeTool {

    private final VectorStore vectorStore;
    private final Pinecone pinecone;

    @Value("${app.rag.rerank.enabled:true}")
    private boolean rerankEnabled;

    @Value("${app.rag.rerank.model:bge-reranker-v2-m3}")
    private String rerankModel;

    @Value("${app.rag.rerank.candidates:15}")
    private int candidateCount;

    @Value("${app.rag.rerank.top-n:3}")
    private int topN;

    @Value("${app.rag.rerank.min-score:0.50}")
    private double minRerankScore;

    @Value("${app.rag.min-similarity-score:0.50}")
    private double minSimilarityScore;

    public BankKnowledgeTool(VectorStore vectorStore, Pinecone pinecone) {
        this.vectorStore = vectorStore;
        this.pinecone = pinecone;
    }

    @Tool(description = """
            Searches the AU Small Finance Bank knowledge base for official product details,
            account types, interest rates, minimum balance/AMB rules, eligibility, KYC/documents,
            video banking, digital banking, and bank policies.
            IMPORTANT: Always pass the `query` parameter in clear, concise ENGLISH keywords
            (for example, "open savings account eligibility documents steps"), even if the user
            spoke in Hindi, Bengali, Hinglish, or Banglish.
            Do NOT call this tool for simple greetings, introductions, thanks, or emotional/frustration remarks.
            """)
    public String searchBankKnowledge(
            @ToolParam(description = "A clear, focused search query about AU Small Finance Bank products, policies, or procedures")
            String query
    ) {
        if (query == null || query.isBlank()) {
            return "NO_MATCHING_CONTEXT";
        }

        List<Document> candidates = vectorStore.similaritySearch(
                SearchRequest.builder()
                        .query(query.trim())
                        .topK(candidateCount)
                        .similarityThreshold(minSimilarityScore)
                        .build()
        );

        if (candidates == null || candidates.isEmpty()) {
            return "NO_MATCHING_CONTEXT";
        }

        List<Snippet> mapped = new ArrayList<>(candidates.size());
        for (Document doc : candidates) {
            Map<String, Object> meta = doc.getMetadata();
            String sourceUrl = meta != null && meta.get("sourceUrl") != null
                    ? meta.get("sourceUrl").toString()
                    : "unknown";
            String title = meta != null && meta.get("title") != null
                    ? meta.get("title").toString()
                    : sourceUrl;
            String text = doc.getText() != null ? doc.getText().trim() : "";
            if (!text.isBlank()) {
                mapped.add(new Snippet(title, sourceUrl, text));
            }
        }

        if (mapped.isEmpty()) {
            return "NO_MATCHING_CONTEXT";
        }

        List<Snippet> selected = uniqueBySource(selectSnippets(query.trim(), mapped));
        if (selected.isEmpty()) {
            return "NO_MATCHING_CONTEXT";
        }

        StringBuilder out = new StringBuilder();
        for (int i = 0; i < selected.size(); i++) {
            Snippet s = selected.get(i);
            out.append("Snippet ").append(i + 1).append("\n")
                    .append("Title: ").append(s.title()).append("\n")
                    .append("Source URL: ").append(s.sourceUrl()).append("\n")
                    .append("Content:\n").append(s.text()).append("\n\n---\n\n");
        }
        return out.toString().trim();
    }

    private List<Snippet> uniqueBySource(List<Snippet> snippets) {
        if (snippets == null || snippets.isEmpty()) {
            return List.of();
        }

        Map<String, Snippet> unique = new LinkedHashMap<>();
        for (Snippet snippet : snippets) {
            String sourceUrl = snippet.sourceUrl() == null ? "" : snippet.sourceUrl().trim();
            String title = snippet.title() == null ? "" : snippet.title().trim();
            String key = !sourceUrl.isBlank()
                    ? sourceUrl
                    : title.toLowerCase(java.util.Locale.ROOT);
            unique.putIfAbsent(key, snippet);
        }
        return new ArrayList<>(unique.values());
    }

    private List<Snippet> selectSnippets(String query, List<Snippet> mapped) {
        if (!rerankEnabled) {
            return mapped.stream().limit(topN).toList();
        }

        try {
            List docsToRerank = new ArrayList<>(mapped.size());
            for (int i = 0; i < mapped.size(); i++) {
                Map<String, Object> docMap = new HashMap<>();
                docMap.put("id", String.valueOf(i));
                docMap.put("text", mapped.get(i).text());
                docsToRerank.add(docMap);
            }

            Map<String, Object> parameters = Map.of("truncate", "END");
            var reranked = pinecone.getInferenceClient().rerank(
                    rerankModel,
                    query,
                    docsToRerank,
                    List.of("text"),
                    topN,
                    true,
                    parameters
            );

            var rankedDocs = reranked.getData();
            if (rankedDocs != null && !rankedDocs.isEmpty()) {
                List<Snippet> selected = new ArrayList<>();
                for (var item : rankedDocs) {
                    Integer idx = item.getIndex();
                    Double score = item.getScore() != null ? item.getScore().doubleValue() : null;
                    if (idx != null && idx >= 0 && idx < mapped.size()) {
                        if (score == null || score >= minRerankScore) {
                            selected.add(mapped.get(idx));
                        }
                    }
                }
                return selected;
            }
        } catch (Exception ignored) {
            // Fall back to top-N vector candidates if reranking fails
        }

        return mapped.stream().limit(topN).toList();
    }

    private record Snippet(String title, String sourceUrl, String text) {
    }
}
