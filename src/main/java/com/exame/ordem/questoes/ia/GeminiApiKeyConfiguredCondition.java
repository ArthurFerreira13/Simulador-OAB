package com.exame.ordem.questoes.ia;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * Habilita os beans de embedding do Gemini somente quando a chave da API
 * está presente. Propriedade vazia ou ausente equivale a provedor desabilitado.
 *
 * <p>O prefixo {@code app.tutor.embedding} é mantido de propósito, para
 * preservar variáveis de ambiente e profiles existentes. Deve coincidir com
 * o prefixo de {@link EmbeddingProperties}.
 */
final class GeminiApiKeyConfiguredCondition implements Condition {

    static final String PROPRIEDADE = "app.tutor.embedding.gemini-api-key";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return StringUtils.hasText(context.getEnvironment().getProperty(PROPRIEDADE));
    }
}