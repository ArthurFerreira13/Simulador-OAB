package com.exame.ordem.legislacao.config;

import com.exame.ordem.legislacao.service.LegislacaoCargaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Dispara a carga ao subir a aplicação, só quando {@code app.legislacao.ingestao.carga-ao-iniciar=true}
 * (variável LEGISLACAO_CARGA_AO_INICIAR). A carga roda em segundo plano; a aplicação sobe normalmente.
 */
@Component
@ConditionalOnProperty(name = "app.legislacao.ingestao.carga-ao-iniciar", havingValue = "true")
class LegislacaoCargaRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LegislacaoCargaRunner.class);

    private final LegislacaoCargaService cargaService;
    private final boolean gerarEmbeddings;

    LegislacaoCargaRunner(LegislacaoCargaService cargaService,
                          @Value("${app.legislacao.ingestao.carga-gerar-embeddings:false}") boolean gerarEmbeddings) {
        this.cargaService = cargaService;
        this.gerarEmbeddings = gerarEmbeddings;
    }

    @Override
    public void run(ApplicationArguments args) {
        boolean iniciou = cargaService.iniciar(gerarEmbeddings, null);
        log.info("Carga de legislação ao iniciar: {}", iniciou ? "disparada em segundo plano" : "já em andamento");
    }
}