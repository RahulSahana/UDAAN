package com.example.demoFde_01.config;

import io.pinecone.clients.Pinecone;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PineconeConfig {

    @Bean
    public Pinecone pineconeClient(@Value("${spring.ai.vectorstore.pinecone.api-key}") String apiKey) {
        return new Pinecone.Builder(apiKey).build();
    }
}
