package com.exame.ordem.legislacao.service;

import com.exame.ordem.legislacao.LegislacaoException;
import com.exame.ordem.legislacao.internal.Contextualizador;
import com.exame.ordem.legislacao.internal.DispositivoPendenteEmbedding;
import com.exame.ordem.legislacao.internal.EmbeddingRepository;
import com.exame.ordem.legislacao.internal.ErrosEmbedding;
import com.exame.ordem.legislacao.internal.NovoEmbedding;
import com.exame.ordem.legislacao.internal.PerfilEmbedding;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Gera, de forma idempotente, os embeddings das versões atuais publicadas. É dirigido pelas PENDÊNCIAS
 * (versões sem vetor para o modelo e o pipeline), então serve tanto para a carga inicial quanto para
 * reindexar só o que mudou. Nenhuma chamada ao provedor acontece dentro de transação de banco.
 *
 * <p><b>Correção</b>: a indexação agora itera TODOS os perfis habilitados
 * ({@code app.legislacao.embedding.gemini.habilitado} e
 * {@code app.legislacao.embedding.ollama.habilitado}). Antes só processava um perfil
 * (o de {@code app.legislacao.embedding.perfil}), o que deixava a tabela do outro provedor
 * vazia mesmo com a V26 criando as duas. {@code perfil} continua sendo o default de CONSULTA,
 * mas não controla mais o que é indexado.
 *
 * <p>Falhas do provedor viravam DEBUG; agora saem como INFO/WARN para que "bean indisponível"
 * não passe em branco (o que explicava a tabela Gemini silenciosamente vazia).
 */
@Service
public class EmbeddingLegislacaoService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingLegislacaoService.class);

    public record ResultadoIndexacao(
            int indexados,
            int falhas,
            boolean interrompidoPorRateLimit,
            int obsoletosDesativados,
            long ativos
    ) {}

    private final EmbeddingRepository repo;
    private final ObjectProvider<EmbeddingModel> gemini;
    private final ObjectProvider<EmbeddingModel> ollama;
    private final boolean habilitado;
    private final String modeloPadrao;
    private final int tamanhoLote;
    private final boolean geminiHabilitado;
    private final boolean ollamaHabilitado;
    private final Map<PerfilEmbedding, AtomicBoolean> rodando = new EnumMap<>(PerfilEmbedding.class);

    EmbeddingLegislacaoService(
            EmbeddingRepository repo,
            @Qualifier("geminiEmbeddingModel") ObjectProvider<EmbeddingModel> gemini,
            @Qualifier("ollamaEmbeddingModel") ObjectProvider<EmbeddingModel> ollama,
            @Value("${app.legislacao.embedding.habilitado:false}") boolean habilitado,
            @Value("${app.legislacao.embedding.modelo:}") String modelo,
            @Value("${app.legislacao.embedding.lote:32}") int tamanhoLote,
            @Value("${app.legislacao.embedding.gemini.habilitado:false}") boolean geminiHabilitado,
            @Value("${app.legislacao.embedding.ollama.habilitado:true}") boolean ollamaHabilitado) {
        this.repo = Objects.requireNonNull(repo, "repo não pode ser nulo");
        this.gemini = Objects.requireNonNull(gemini, "gemini não pode ser nulo");
        this.ollama = Objects.requireNonNull(ollama, "ollama não pode ser nulo");
        this.habilitado = habilitado;
        this.modeloPadrao = modelo == null ? "" : modelo;
        this.tamanhoLote = Math.max(1, Math.min(tamanhoLote, 100));
        this.geminiHabilitado = geminiHabilitado;
        this.ollamaHabilitado = ollamaHabilitado;
        for (PerfilEmbedding p : PerfilEmbedding.values()) {
            rodando.put(p, new AtomicBoolean(false));
        }
    }

    /** Varredura periódica, um perfil habilitado por vez. Barata quando não há pendências. */
    @Scheduled(fixedDelayString = "${app.legislacao.embedding.intervalo:PT5M}", initialDelayString = "PT1M")
    void varrer() {
        if (!habilitado) {
            return;
        }
        for (PerfilEmbedding p : PerfilEmbedding.values()) {
            if (!habilitadoPara(p)) {
                continue;
            }
            try {
                ResultadoIndexacao r = indexarPendentes(p);
                if (r.indexados() > 0 || r.falhas() > 0 || r.obsoletosDesativados() > 0) {
                    log.info("Embeddings da legislação [{}]: {}", p, r);
                }
            } catch (LegislacaoException e) {
                // Antes era DEBUG; agora INFO, para "bean não disponível" ficar visível.
                log.info("Varredura [{}] ignorada: {}", p, e.getMessage());
            } catch (RuntimeException e) {
                log.warn("Falha na varredura [{}]: {}", p, e.getMessage(), e);
            }
        }
    }

    /**
     * Compatibilidade: chamado por {@code LegislacaoCargaService} e {@code SenadoLegislacaoIngestaoService}.
     * Agora itera todos os perfis habilitados; uma falha em um perfil não impede o outro.
     */
    public ResultadoIndexacao indexarPendentes() {
        int indexados = 0, falhas = 0, obsoletos = 0;
        boolean rl = false;
        long ativos = 0;
        for (PerfilEmbedding p : PerfilEmbedding.values()) {
            if (!habilitadoPara(p)) {
                continue;
            }
            try {
                ResultadoIndexacao r = indexarPendentes(p);
                indexados += r.indexados();
                falhas += r.falhas();
                obsoletos += r.obsoletosDesativados();
                rl |= r.interrompidoPorRateLimit();
                ativos += r.ativos();
            } catch (RuntimeException e) {
                log.warn("Perfil {} falhou em indexarPendentes(): {}", p, e.getMessage());
            }
        }
        return new ResultadoIndexacao(indexados, falhas, rl, obsoletos, ativos);
    }

    public ResultadoIndexacao indexarPendentes(PerfilEmbedding perfil) {
        Objects.requireNonNull(perfil, "perfil não pode ser nulo");
        if (!habilitadoPara(perfil)) {
            return new ResultadoIndexacao(0, 0, false, 0, repo.contarAtivos(perfil));
        }
        EmbeddingModel model = resolverModelo(perfil);
        if (model == null) {
            throw new LegislacaoException("EmbeddingModel do perfil " + perfil + " não está disponível.");
        }
        AtomicBoolean flag = rodando.get(perfil);
        if (!flag.compareAndSet(false, true)) {
            throw new LegislacaoException("Indexação já em andamento para o perfil " + perfil + ".");
        }
        String modelo = (modeloPadrao == null || modeloPadrao.isBlank())
                ? perfil.modeloPadrao()
                : modeloPadrao;
        try {
            int obsoletos = repo.desativarObsoletos(perfil);
            int indexados = 0;
            int falhas = 0;
            boolean interrompidoPorRateLimit = false;
            UUID cursor = EmbeddingRepository.INICIO;

            while (!interrompidoPorRateLimit) {
                List<DispositivoPendenteEmbedding> lote = repo.pendentes(
                        perfil, modelo, Contextualizador.VERSAO, cursor, tamanhoLote
                );
                if (lote.isEmpty()) {
                    break;
                }
                cursor = lote.get(lote.size() - 1).versaoId();

                List<String> textos = new ArrayList<>(lote.size());
                for (DispositivoPendenteEmbedding p : lote) {
                    textos.add(Contextualizador.montar(p.nomeNorma(), p.caminho(), p.textoPai(), p.texto()));
                }

                List<Embedding> vetores = new ArrayList<>(lote.size());
                try {
                    vetores.addAll(model.embedAll(textos.stream().map(TextSegment::from).toList()).content());
                } catch (RuntimeException e) {
                    if (ErrosEmbedding.ehRateLimit(e)) {
                        log.warn("[{}] Rate limit do provedor de embedding; indexação interrompida: {}",
                                perfil, e.getMessage());
                        interrompidoPorRateLimit = true;
                        break;
                    }
                    // Falha no lote: isola o item problemático tentando um a um.
                    vetores.clear();
                    for (String t : textos) {
                        try {
                            vetores.add(embedirUm(model, t));
                        } catch (RuntimeException itemRateLimit) {
                            if (ErrosEmbedding.ehRateLimit(itemRateLimit)) {
                                log.warn("[{}] Rate limit durante fallback item a item; indexação interrompida: {}",
                                        perfil, itemRateLimit.getMessage());
                                interrompidoPorRateLimit = true;
                                break;
                            }
                            throw itemRateLimit;
                        }
                    }
                }

                List<NovoEmbedding> gravar = new ArrayList<>(lote.size());
                for (int i = 0; i < vetores.size() && i < lote.size(); i++) {
                    Embedding emb = vetores.get(i);
                    if (emb == null || emb.vector().length != PerfilEmbedding.DIMENSAO) {
                        falhas++;
                        continue;
                    }
                    DispositivoPendenteEmbedding p = lote.get(i);
                    gravar.add(new NovoEmbedding(
                            p.versaoId(),
                            p.normaId(),
                            modelo,
                            null,
                            Contextualizador.VERSAO,
                            Contextualizador.hash(modelo, Contextualizador.VERSAO, textos.get(i)),
                            textos.get(i),
                            emb.vector()
                    ));
                }

                if (interrompidoPorRateLimit && vetores.size() < lote.size()) {
                    falhas += (lote.size() - vetores.size());
                }

                indexados += repo.inserir(perfil, gravar);
            }

            return new ResultadoIndexacao(
                    indexados,
                    falhas,
                    interrompidoPorRateLimit,
                    obsoletos,
                    repo.contarAtivos(perfil)
            );
        } finally {
            flag.set(false);
        }
    }

    private boolean habilitadoPara(PerfilEmbedding p) {
        return switch (p) {
            case GEMINI -> geminiHabilitado;
            case OLLAMA -> ollamaHabilitado;
        };
    }

    private EmbeddingModel resolverModelo(PerfilEmbedding perfil) {
        return (perfil == PerfilEmbedding.GEMINI ? gemini : ollama).getIfAvailable();
    }

    private Embedding embedirUm(EmbeddingModel model, String texto) {
        try {
            return model.embed(texto).content();
        } catch (RuntimeException e) {
            if (ErrosEmbedding.ehRateLimit(e)) {
                throw e;
            }
            log.warn("Item não indexado (falha do provedor): {}", e.getMessage());
            return null;
        }
    }
}