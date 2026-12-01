package com.exame.ordem.legislacao.service;

import com.exame.ordem.legislacao.dto.FiltroSenadoLegislacao;
import com.exame.ordem.legislacao.dto.ResumoIngestaoLote;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Disparador da carga das normas do Exame de Ordem. Roda em segundo plano, uma norma por vez
 * (a fonte externa tem rate limit; o ritmo é controlado no cliente HTTP), e permite consultar o andamento.
 * Reexecutar é seguro: normas já publicadas com o mesmo texto voltam como SEM_MUDANCA.
 */
@Service
public class LegislacaoCargaService {

    private static final Logger log = LoggerFactory.getLogger(LegislacaoCargaService.class);

    public record NormaAlvo(String tipo, String numero, int ano, String nomeCurto, Set<String> aliases) {}

    public enum Estado { OCIOSO, EXECUTANDO, CONCLUIDO }

    public record ResultadoNorma(String norma, boolean sucesso, int sucessos, int falhas, String detalhe) {}

    public record StatusCarga(
            Estado estado,
            Instant iniciadoEm,
            Instant finalizadoEm,
            int total,
            int concluidas,
            String atual,
            List<ResultadoNorma> resultados,
            String embeddings
    ) {}

    /** Normas do edital (tipo = sigla do Senado). Cada uma tem texto conhecido no Planalto. */
    static final List<NormaAlvo> NORMAS_DO_EXAME = List.of(
            new NormaAlvo("CON", null, 1988, "Constituição Federal",
                    Set.of("cf", "cf 88", "constituicao federal", "constituicao da republica")),
            new NormaAlvo("DEL", "4657", 1942, "LINDB",
                    Set.of("lindb", "lei de introducao as normas do direito brasileiro", "lei de introducao ao codigo civil")),
            new NormaAlvo("LEI", "8906", 1994, "Estatuto da OAB",
                    Set.of("estatuto da oab", "estatuto da advocacia", "eoab", "lei 8906 1994")),
            new NormaAlvo("LEI", "10406", 2002, "Código Civil",
                    Set.of("cc", "codigo civil", "cc 02")),
            new NormaAlvo("LEI", "13105", 2015, "Código de Processo Civil",
                    Set.of("cpc", "codigo de processo civil", "cpc 15")),
            new NormaAlvo("DEL", "2848", 1940, "Código Penal",
                    Set.of("cp", "codigo penal")),
            new NormaAlvo("DEL", "3689", 1941, "Código de Processo Penal",
                    Set.of("cpp", "codigo de processo penal")),
            new NormaAlvo("DEL", "5452", 1943, "CLT",
                    Set.of("clt", "consolidacao das leis do trabalho")),
            new NormaAlvo("LEI", "8078", 1990, "Código de Defesa do Consumidor",
                    Set.of("cdc", "codigo de defesa do consumidor")),
            new NormaAlvo("LEI", "5172", 1966, "Código Tributário Nacional",
                    Set.of("ctn", "codigo tributario nacional")),
            new NormaAlvo("LEI", "8069", 1990, "Estatuto da Criança e do Adolescente",
                    Set.of("eca", "estatuto da crianca e do adolescente"))
    );

    private final SenadoLegislacaoIngestaoService ingestaoService;
    private final EmbeddingLegislacaoService embeddingService;
    private final boolean cargaAutomatica;
    private final boolean gerarEmbeddingsAutomatico;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "legislacao-carga");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean rodando = new AtomicBoolean(false);

    private volatile StatusCarga status = new StatusCarga(Estado.OCIOSO, null, null, 0, 0, null, List.of(), null);

    public LegislacaoCargaService(
            SenadoLegislacaoIngestaoService ingestaoService,
            EmbeddingLegislacaoService embeddingService,
            @Value("${app.legislacao.carga-automatica:false}") boolean cargaAutomatica,
            @Value("${app.legislacao.gerar-embeddings-automatico:false}") boolean gerarEmbeddingsAutomatico) {
        this.ingestaoService = ingestaoService;
        this.embeddingService = embeddingService;
        this.cargaAutomatica = cargaAutomatica;
        this.gerarEmbeddingsAutomatico = gerarEmbeddingsAutomatico;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void aoIniciarAplicacao() {
        if (!cargaAutomatica) {
            return;
        }
        boolean disparada = iniciar(gerarEmbeddingsAutomatico, List.of());
        log.info("Carga automática de legislação disparada: {}", disparada);
    }

    public StatusCarga status() {
        return status;
    }

    /**
     * Dispara a carga em segundo plano.
     *
     * @param filtroNomes nomes (ou parte do nome) das normas a carregar; vazio carrega todas
     * @return false se já há uma carga em andamento
     */
    public boolean iniciar(boolean gerarEmbeddings, List<String> filtroNomes) {
        return iniciar(gerarEmbeddings, filtroNomes, false);
    }

    /**
     * @param reprocessar reaplica o parser mesmo com o texto da fonte idêntico ao já publicado
     *                    (use depois de corrigir o parser; sem isso a carga volta SEM_MUDANCA)
     */
    public boolean iniciar(boolean gerarEmbeddings, List<String> filtroNomes, boolean reprocessar) {
        List<NormaAlvo> alvos = selecionar(filtroNomes);
        if (alvos.isEmpty()) {
            throw new IllegalArgumentException("Nenhuma norma da lista corresponde ao filtro informado.");
        }
        if (!rodando.compareAndSet(false, true)) {
            return false;
        }
        status = new StatusCarga(Estado.EXECUTANDO, Instant.now(), null, alvos.size(), 0, null, List.of(), null);
        executor.submit(() -> executar(alvos, gerarEmbeddings, reprocessar));
        return true;
    }

    private List<NormaAlvo> selecionar(List<String> filtroNomes) {
        if (filtroNomes == null || filtroNomes.isEmpty()) {
            return NORMAS_DO_EXAME;
        }
        List<String> termos = filtroNomes.stream().map(t -> t.toLowerCase(Locale.ROOT).trim()).toList();
        return NORMAS_DO_EXAME.stream()
                .filter(n -> termos.stream().anyMatch(t ->
                        n.nomeCurto().toLowerCase(Locale.ROOT).contains(t) || n.aliases().contains(t)))
                .toList();
    }

    private void executar(List<NormaAlvo> alvos, boolean gerarEmbeddings, boolean reprocessar) {
        Instant inicio = status.iniciadoEm();
        List<ResultadoNorma> resultados = new ArrayList<>();
        try {
            for (NormaAlvo alvo : alvos) {
                atualizar(inicio, alvos.size(), alvo.nomeCurto(), resultados, null);
                resultados.add(ingerir(alvo, reprocessar));
            }

            String embeddings = null;
            if (gerarEmbeddings && resultados.stream().anyMatch(ResultadoNorma::sucesso)) {
                atualizar(inicio, alvos.size(), "embeddings", resultados, null);
                try {
                    embeddings = String.valueOf(embeddingService.indexarPendentes());
                } catch (RuntimeException e) {
                    embeddings = "não executado: " + e.getMessage();
                    log.warn("Indexação vetorial após a carga não executada: {}", e.getMessage());
                }
            }
            status = new StatusCarga(Estado.CONCLUIDO, inicio, Instant.now(), alvos.size(), resultados.size(),
                    null, List.copyOf(resultados), embeddings);
            long falhas = resultados.stream().filter(r -> !r.sucesso()).count();
            log.info("Carga de legislação concluída: {} norma(s), {} com falha. {}", resultados.size(), falhas, resultados);
        } catch (RuntimeException e) {
            log.error("Carga de legislação interrompida: {}", e.getMessage(), e);
            status = new StatusCarga(Estado.CONCLUIDO, inicio, Instant.now(), alvos.size(), resultados.size(),
                    null, List.copyOf(resultados), "carga interrompida: " + e.getMessage());
        } finally {
            rodando.set(false);
        }
    }

    private ResultadoNorma ingerir(NormaAlvo alvo, boolean reprocessar) {
        try {
            var filtro = FiltroSenadoLegislacao.normaEspecifica(
                    alvo.tipo(), alvo.numero(), alvo.ano(), alvo.nomeCurto(), null, alvo.aliases(), Set.of(), reprocessar);
            ResumoIngestaoLote resumo = ingestaoService.ingerirPorFiltro(filtro, false);
            boolean ok = resumo.totalProcessadas() > 0 && resumo.falhas() == 0;
            String detalhe = resumo.totalProcessadas() == 0
                    ? "nenhuma norma encontrada (Senado sem resultado e sem fonte oficial conhecida)"
                    : resumo.falhas() > 0 ? "falha na ingestão; veja o log" : "ok";
            log.info("Carga: {} -> {}", alvo.nomeCurto(), resumo);
            return new ResultadoNorma(alvo.nomeCurto(), ok, resumo.sucessos(), resumo.falhas(), detalhe);
        } catch (RuntimeException e) {
            log.error("Carga: falha em {}: {}", alvo.nomeCurto(), e.getMessage(), e);
            return new ResultadoNorma(alvo.nomeCurto(), false, 0, 1, e.getMessage());
        }
    }

    private void atualizar(Instant inicio, int total, String atual, List<ResultadoNorma> resultados, String embeddings) {
        status = new StatusCarga(Estado.EXECUTANDO, inicio, null, total, resultados.size(), atual,
                List.copyOf(resultados), embeddings);
    }

    @PreDestroy
    void encerrar() {
        executor.shutdownNow();
    }
}