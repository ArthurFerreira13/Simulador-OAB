package com.exame.ordem.questoes.ia;

import com.exame.ordem.tutor.service.EmbeddingIndexador;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.pgvector.PgVectorEmbeddingStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Configuração dos beans de embedding do Ollama.
 *
 * <p><b>Transição:</b> {@link EmbeddingProperties} é registrada aqui
 * temporariamente, assim como em {@code GeminiEmbeddingConfig}. Quando o
 * registro de propriedades de Questões IA for centralizado, remover o
 * {@code @EnableConfigurationProperties} das duas classes.
 */
@Configuration
@EnableConfigurationProperties(EmbeddingProperties.class)
class OllamaEmbeddingConfig {

    @Bean("ollamaEmbeddingModel")
    EmbeddingModel ollamaEmbeddingModel(EmbeddingProperties cfg) {
        return OllamaEmbeddingModel.builder()
                .baseUrl(cfg.ollamaUrl())
                .modelName(cfg.ollamaModel())
                .timeout(cfg.timeout())
                .build();
    }

    @Bean("ollamaEmbeddingStore")
    EmbeddingStore<TextSegment> ollamaEmbeddingStore(DataSource dataSource, EmbeddingProperties cfg) {
        return PgVectorEmbeddingStore.datasourceBuilder()
                .datasource(dataSource)
                .table("comentario_embedding_ollama")
                .dimension(cfg.ollamaDimension())
                .createTable(false)
                .dropTableFirst(false)
                .build();
    }

    @Bean("ollamaIndexador")
    @ConditionalOnProperty(prefix = "app.tutor.ollama-indexador", name = "habilitado", havingValue = "true")
    EmbeddingIndexador ollamaIndexador(
            JdbcTemplate jdbc,
            @Qualifier("ollamaEmbeddingModel") EmbeddingModel model,
            @Qualifier("ollamaEmbeddingStore") EmbeddingStore<TextSegment> store) {

        var provedor = ProvedorEmbedding.OLLAMA;
        var repo = new ComentariosPendentesRepository(jdbc, provedor);
        return new EmbeddingIndexador(repo, model, store, provedor.prefixoLog());
    }
}