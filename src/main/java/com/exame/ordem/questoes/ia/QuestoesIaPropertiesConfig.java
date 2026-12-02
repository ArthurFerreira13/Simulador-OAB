package com.exame.ordem.questoes.ia;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Registro das propriedades de Questões IA. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({
        EmbeddingProperties.class,
        RagProperties.class,
        EmbeddingProvedorProperties.class
})
class QuestoesIaPropertiesConfig {
}