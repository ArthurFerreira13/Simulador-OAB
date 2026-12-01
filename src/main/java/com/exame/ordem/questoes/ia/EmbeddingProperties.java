package com.exame.ordem.questoes.ia;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Configuração de embeddings de Questões IA (Gemini e Ollama).
 * Prefixo mantido em app.tutor.embedding para preservar variáveis
 * de ambiente e profiles existentes.
 */
@Validated
@ConfigurationProperties("app.tutor.embedding")
public record EmbeddingProperties(
        String geminiApiKey,
        @NotBlank @DefaultValue("gemini-embedding-001") String model,
        @Positive @DefaultValue("768") int geminiDimension,
        @NotBlank @DefaultValue("http://localhost:11434") String ollamaUrl,
        @NotBlank @DefaultValue("nomic-embed-text") String ollamaModel,
        @Positive @DefaultValue("768") int ollamaDimension,
        @DurationMin(millis = 1) @DefaultValue("30s") Duration timeout,
        @Positive @DefaultValue("2") int maxConcurrency,
        @DurationMin(millis = 1) @DefaultValue("3s") Duration esperaNaFila
) {
    public EmbeddingProperties {
        geminiApiKey = geminiApiKey == null ? null : geminiApiKey.trim();
    }
}