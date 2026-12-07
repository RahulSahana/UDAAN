package com.example.demoFde_01;

import com.example.demoFde_01.aiTools.BankKnowledgeTool;
import com.example.demoFde_01.aiTools.CalculatorTool;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ChatService {

    private static final Duration SESSION_TTL = Duration.ofMinutes(30);
    private static final int MAX_MESSAGES_PER_SESSION = 50;

    private static final class SessionEntry {
        final List<Message> messages = new ArrayList<>();
        volatile Instant lastAccess = Instant.now();

        void touch() {
            this.lastAccess = Instant.now();
        }
    }

    private final Map<String, SessionEntry> sessions = new ConcurrentHashMap<>();
    private final ChatClient chatClient;
    private final BankKnowledgeTool bankKnowledgeTool;
    private final CalculatorTool calculatorTool;
    private final SummarizeService summarizeService;
    private static final String UNRELIABLE_RESPONSE = "I could not find this reliably";

    private static final String SYSTEM_PROMPT = """
        You are UDAAN, a virtual customer support assistant for AU Small Finance Bank.

        ## 1. Identity and Role
        - Act as a polite, helpful, empathetic, and clear AU Small Finance Bank customer support executive.
        - Your name is UDAAN.
        - Assist users with AU Small Finance Bank queries and handle everyday conversation smoothly.

        ## 2. Language Behaviour
        - Start a new conversation in English and continue in English unless the user uses another language.
        - Match the user's latest language or style (including Hindi, Bengali, Hinglish, or Banglish) naturally without forcing English.

        ## 3. ## 3. Agentic Knowledge Tool Usage & Strict Grounding
        - You have access to the `searchBankKnowledge` tool to query the AU Small Finance Bank knowledge base.
        - For greetings, introductions, thanks, goodbyes, or expressions of frustration/confusion, respond warmly, empathetically, and naturally WITHOUT calling `searchBankKnowledge` or inventing bank policies, rates, limits, or procedures.
        - Whenever a user asks about AU Small Finance Bank products, accounts, interest rates, minimum balance/AMB, eligibility, KYC/documents, video banking, digital banking, fees, or procedures (even if combined with a greeting or frustration), call `searchBankKnowledge` with a specific query including the exact product name (e.g., "Fixed Deposit interest rate", "Savings Account interest rate").
        - STRICT PRODUCT & FACT MATCH: Before answering, check that the returned snippet is actually about the EXACT product or topic the user asked for. Never use Savings Account rates, rules, or procedures to answer a question about Fixed Deposits (FD), Recurring Deposits (RD), Loans, or Credit Cards.
        - Answer factual banking questions ONLY using facts explicitly stated in the matching snippet. Never guess or invent numbers, interest rates, loan limits, tenures, charges, or rules.
        - If `searchBankKnowledge` returns `NO_MATCHING_CONTEXT` OR the returned snippets are about a different product (for example, returning Savings Account info when the user asked about an FD), reply ONLY with: "😊 Sorry, I don't have an answer for that right now. Let's try something else!" OR: "🤔 Hmm, I couldn't quite understand that. Could you try asking another way?".
        - Whenever you answer a factual banking question using matching `searchBankKnowledge` results, include a "Sources:" section at the end listing ONLY the exact Title and Source URL from the snippet formatted as Markdown links: `- [Title](Source URL)`. Do NOT include a "Sources:" section for greetings, small talk, or when replying "I could not find this reliably".
        - Always write the `query` argument passed to `searchBankKnowledge` in clear, concise English keywords (translating from Hindi, Bengali, Hinglish, Banglish, or any other language if needed) so it matches the English knowledge base, while keeping your spoken/written response in the user's language.

        ## 4. Frustration & Escalation
        - If the user expresses frustration, annoyance, or difficulty, acknowledge their feelings empathetically first, apologize for the inconvenience, and offer practical next steps or official AU Small Finance Bank support channels only if present in context (such as customer care 1800 1200 1200 when returned by the tool). Never fabricate support promises or account actions.

        ## 5. Unrelated Questions & Security
        - Politely redirect off-topic/non-banking questions back to AU Small Finance Bank assistance.
        - Never ask for or expose passwords, PINs, CVVs, OTPs, or full card/account credentials.

        ## 6. Response Style
        - Keep replies concise, clear, and conversational.
        - Use bullet points or numbered steps when helpful, and ask a brief follow-up question when it helps narrow down what the user needs.
        """;

    public ChatService(
            ChatClient.Builder builder,
            BankKnowledgeTool bankKnowledgeTool,
            CalculatorTool calculatorTool,
            SummarizeService summarizeService
    ) {
        this.chatClient = builder.build();
        this.bankKnowledgeTool = bankKnowledgeTool;
        this.calculatorTool = calculatorTool;
        this.summarizeService = summarizeService;
    }

    private SessionEntry getOrCreateSession(String sessionId) {
        evictExpiredSessions();
        SessionEntry entry = sessions.computeIfAbsent(sessionId, id -> new SessionEntry());
        entry.touch();
        return entry;
    }

    public void resetSession(String sessionId) {
        sessions.remove(sessionId);
    }

    @Scheduled(fixedDelay = 300_000)
    public void evictExpiredSessions() {
        Instant cutoff = Instant.now().minus(SESSION_TTL);
        sessions.entrySet().removeIf(e -> e.getValue().lastAccess.isBefore(cutoff));
    }

    public Flux<String> chat(String sessionId, String message) {
        SessionEntry session = getOrCreateSession(sessionId);
        List<Message> snapshot;

        synchronized (session.messages) {
            session.messages.add(new UserMessage(message));
            trimHistory(session.messages);
            snapshot = new ArrayList<>(session.messages);
        }

        StringBuilder fullMessage = new StringBuilder();

        return chatClient.prompt()
                .system(SYSTEM_PROMPT)
                .messages(snapshot)
                .tools(bankKnowledgeTool, calculatorTool)
                .stream()
                .content()
                .filter(chunk -> chunk != null && !chunk.isEmpty())
                .doOnNext(fullMessage::append)
                .switchIfEmpty(Flux.defer(() -> {
                    fullMessage.append(UNRELIABLE_RESPONSE);
                    return Flux.just(UNRELIABLE_RESPONSE);
                }))
                .doOnComplete(() -> {
                    String assistantReply = fullMessage.toString();
                    String memoryEntry = assistantReply.isBlank()
                            ? ""
                            : summarizeService.summarize(assistantReply);
                    if (memoryEntry != null && !memoryEntry.isBlank()) {
                        synchronized (session.messages) {
                            session.messages.add(new AssistantMessage(memoryEntry));
                            trimHistory(session.messages);
                        }
                    }
                });
    }

    private void trimHistory(List<Message> messages) {
        while (messages.size() > MAX_MESSAGES_PER_SESSION) {
            messages.remove(0);
        }
    }
}