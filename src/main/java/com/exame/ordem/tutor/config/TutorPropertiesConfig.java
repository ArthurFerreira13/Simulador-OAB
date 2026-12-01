package com.exame.ordem.tutor.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Registro das propriedades de configuração do módulo Tutor.
 *
 * <p>{@link RagProperties} continua registrada aqui enquanto permanecer em
 * {@code tutor.config}. Quando for movida para Questões IA, deixa de ser
 * listada neste arquivo.
 */
@Configuration
@EnableConfigurationProperties({
        TutorProperties.class,
        CascataProperties.class,
        RagProperties.class,
        SemanticCacheProperties.class
})
class TutorPropertiesConfig {
}