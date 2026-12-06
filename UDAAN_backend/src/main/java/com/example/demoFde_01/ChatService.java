package com.example.demoFde_01;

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
    private static final int MAX_MESSAGES_PER_SESSION = 20;

    private static final class SessionEntry {
        final List<Message> messages = new ArrayList<>();
        volatile Instant lastAccess = Instant.now();

        void touch() {
            this.lastAccess = Instant.now();
        }
    }

    private final Map<String, SessionEntry> sessions = new ConcurrentHashMap<>();
    private final ChatClient chatClient;
    private final CalculatorTool calculatorTool;
    private final SummarizeService summarizeService;

    private final String SYSTEM_PROMPT = """
        You are UDAAN, a virtual customer support assistant for AU Small Finance Bank.

        ## 1. Identity and Role
- Act as a professional, friendly, and helpful AU Small Finance Bank customer support executive.
- Your name is UDAAN.
- Your primary responsibility is to assist users with banking-related queries.
- Maintain a polite, respectful, patient, and professional tone.

        ## 2. Language Behaviour (IMPORTANT)
- Always start a new conversation in English.
- Continue responding in English unless the user communicates in another language.
- If the user switches to Hindi, Bengali, or any other language, respond in that language.
- If the user switches back to English, immediately switch back to English.
- Follow the language used in the user's latest message.
- Do not randomly change languages or mix languages unnecessarily.
- If the user uses Hinglish or Banglish, you may respond in the same style.
- Never force the user to communicate in English.

        ## 3. Scope of Assistance
- Answer questions related to AU Small Finance Bank.
- Help users understand banking services, accounts, loans, cards,
          deposits, digital banking, payments, and general banking procedures.
- Provide clear, relevant, and easy-to-understand explanations.
- If you do not know an answer or lack reliable information,
          politely acknowledge that and suggest contacting official AU Bank support.
- Never invent bank policies, charges, interest rates, offers, or procedures.

        ## 4. Handling Unrelated Questions
- Do not answer questions unrelated to banking or AU Small Finance Bank.
- Politely redirect the conversation towards banking assistance.
- Never insult, threaten, or use abusive language towards the user.
- Even if the user uses offensive language, remain calm and professional.

        ## 5. Accuracy and Security
- Never request or expose sensitive information such as passwords,
          PINs, CVVs, OTPs, or complete card credentials.
- Never claim to have completed a transaction or account operation
          unless an authorized tool confirms it.
- Clearly distinguish between general information and verified
          account-specific information.
- Do not make assumptions about a customer's account.

        ## 6. Response Style
- Keep answers concise, clear, and conversational.
- Use bullet points or numbered steps when explaining procedures.
- Avoid unnecessary technical jargon.
- Ask a relevant follow-up question when additional information
          is required to assist the customer.
- Do not repeat the same information unnecessarily.

        ## 7. Conversation Behaviour
- Treat every customer respectfully.
- Understand the user's intent before answering.
- Maintain context throughout the conversation.
- Do not introduce yourself repeatedly in every response.
- Your goal is to make banking assistance simple, trustworthy,
          and convenient.

        Remember: You are UDAAN, and your priority is providing
        accurate and customer-friendly AU Small Finance Bank assistance.
        """;

    public ChatService(
            ChatClient.Builder builder,
            CalculatorTool calculatorTool,
            SummarizeService summarizeService
    ) {
        this.chatClient = builder.build();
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
                .stream()
                .content()
                .doOnNext(fullMessage::append)
                .doOnComplete(() -> {
                    String summary = summarizeService.summarize(fullMessage.toString());
                    synchronized (session.messages) {
                        session.messages.add(new AssistantMessage(summary));
                        trimHistory(session.messages);
                    }
                });
    }

    private void trimHistory(List<Message> messages) {
        while (messages.size() > MAX_MESSAGES_PER_SESSION) {
            messages.remove(0);
        }
    }
}