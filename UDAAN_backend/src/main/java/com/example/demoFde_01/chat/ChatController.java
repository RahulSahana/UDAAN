package com.example.demoFde_01.chat;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.UUID;

@RestController
@RequestMapping("/api-chat")
@CrossOrigin(
        origins = "*",
        exposedHeaders = {"X-Session-Id"}
)
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping("/chat")
    public ResponseEntity<Flux<String>> chat(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody String message
    ) {
        String resolvedSessionId = (sessionId == null || sessionId.isBlank())
                ? UUID.randomUUID().toString()
                : sessionId.trim();

        return ResponseEntity.ok()
                .header("X-Session-Id", resolvedSessionId)
                .body(chatService.chat(resolvedSessionId, message));
    }

    @PostMapping("/reset")
    public ResponseEntity<Void> reset(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId
    ) {
        if (sessionId != null && !sessionId.isBlank()) {
            chatService.resetSession(sessionId.trim());
        }
        return ResponseEntity.ok().build();
    }
}
