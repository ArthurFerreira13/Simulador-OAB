package com.exame.ordem.tutor.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Registro das propriedades de configuração do módulo Tutor. */
@Configuration
@EnableConfigurationProperties({
        TutorProperties.class,
        CascataProperties.class,
        SemanticCacheProperties.class
})
class TutorPropertiesConfig {
}