package com.exame.ordem.questoes.ia;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Escolha do provedor de embedding. Prefixo mantido em app.tutor.rag para
 * preservar a variável app.tutor.rag.ollama-habilitado já existente.
 */
@Validated
@ConfigurationProperties("app.tutor.rag")
public record EmbeddingProvedorProperties(
        @DefaultValue("true") boolean ollamaHabilitado
) {}