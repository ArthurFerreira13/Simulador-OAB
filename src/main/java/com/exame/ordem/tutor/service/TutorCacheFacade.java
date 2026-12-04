
package com.exame.ordem.tutor.service;

import com.exame.ordem.system.cache.CacheConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;

@Component
class TutorCacheFacade {

    private static final Logger log =
            LoggerFactory.getLogger(TutorCacheFacade.class);

    private final Cache llmCache;
    private final SemanticCacheService semanticCache;

    TutorCacheFacade(
            CacheManager cacheManager,
            SemanticCacheService semanticCache
    ) {
        Objects.requireNonNull(
                cacheManager,
                "CacheManager não pode ser nulo"
        );

        this.semanticCache = Objects.requireNonNull(
                semanticCache,
                "SemanticCacheService não pode ser nulo"
        );

        this.llmCache = cacheManager.getCache(CacheConfig.LLM_RESPOSTA);

        if (this.llmCache == null) {
            log.warn(
                    "Cache exato '{}' não encontrado. "
                            + "O Tutor continuará utilizando o cache semântico "
                            + "somente para questões OAB.",
                    CacheConfig.LLM_RESPOSTA
            );
        }
    }

    // =========================================================
    // BUSCA NO CACHE
    // =========================================================

    /**
     * Compatibilidade com chamadas antigas.
     *
     * Sem questaoId, a consulta utiliza somente o cache exato.
     */
    Optional<String> buscar(
            String chave,
            String mensagem
    ) {
        return buscar(chave, mensagem, null);
    }

    /**
     * Consulta primeiro o cache exato.
     *
     * Conversa livre:
     * - Utiliza exclusivamente cache exato.
     * - A chave deve considerar a pergunta e as fontes legislativas.
     *
     * Questão OAB:
     * - Consulta primeiro o cache exato.
     * - Se não encontrar, consulta o cache semântico isolado pela questão.
     */
    Optional<String> buscar(
            String chave,
            String mensagem,
            Integer questaoId
    ) {

        // 1. CACHE EXATO
        if (chaveValida(chave) && llmCache != null) {
            try {
                String resposta = llmCache.get(chave, String.class);

                if (respostaValida(resposta)) {
                    log.debug(
                            "Cache exato HIT (questao={}).",
                            questaoId
                    );

                    return Optional.of(resposta);
                }

            } catch (RuntimeException e) {
                log.warn(
                        "Falha ao consultar cache exato do Tutor: {}",
                        e.getMessage()
                );
            }
        }

        /*
         * 2. CONVERSA LIVRE
         *
         * Não utiliza cache semântico porque a consulta semântica
         * atual não considera a identidade das fontes legislativas.
         */
        if (questaoId == null) {
            log.debug(
                    "Cache semântico ignorado para conversa livre."
            );

            return Optional.empty();
        }

        if (!mensagemValida(mensagem)) {
            return Optional.empty();
        }

        /*
         * 3. CACHE SEMÂNTICO
         *
         * Somente para questões OAB.
         * O SemanticCacheService controla:
         * - questão;
         * - versão do prompt;
         * - similaridade mínima;
         * - embedding da pergunta.
         */
        try {
            Optional<SemanticCacheService.RespostaCache> resultado =
                    semanticCache.buscar(mensagem, questaoId);

            if (resultado.isEmpty()) {
                return Optional.empty();
            }

            SemanticCacheService.RespostaCache respostaCache =
                    resultado.get();

            if (!respostaValida(respostaCache.resposta())) {
                return Optional.empty();
            }

            log.debug(
                    "Cache semântico HIT (questao={}, similaridade={}).",
                    questaoId,
                    respostaCache.similaridade()
            );

            return Optional.of(respostaCache.resposta());

        } catch (RuntimeException e) {
            log.warn(
                    "Falha ao consultar cache semântico do Tutor: {}",
                    e.getMessage()
            );

            return Optional.empty();
        }
    }

    // =========================================================
    // ARMAZENAMENTO NO CACHE
    // =========================================================

    /**
     * Compatibilidade com chamadas antigas.
     *
     * Sem questaoId, armazena somente no cache exato.
     */
    void armazenar(
            String chave,
            String mensagem,
            String resposta
    ) {
        armazenar(chave, mensagem, resposta, null);
    }

    /**
     * Armazena a resposta no cache exato e, quando houver questaoId,
     * também no cache semântico.
     */
    void armazenar(
            String chave,
            String mensagem,
            String resposta,
            Integer questaoId
    ) {

        if (!mensagemValida(mensagem)) {
            log.debug("Cache ignorado: mensagem vazia.");
            return;
        }

        if (!respostaValida(resposta)) {
            log.debug("Cache ignorado: resposta vazia.");
            return;
        }

        /*
         * Evita armazenar perguntas suspeitas.
         * Isso protege o cache contra conteúdo que possa contaminar
         * respostas reutilizadas por outros alunos.
         */
        if (PerguntaSuspeita.parece(mensagem)) {
            log.debug(
                    "Armazenamento em cache ignorado para pergunta suspeita."
            );

            return;
        }

        // 1. CACHE EXATO
        if (chaveValida(chave) && llmCache != null) {
            try {
                llmCache.put(chave, resposta);

                log.debug(
                        "Resposta armazenada no cache exato (questao={}).",
                        questaoId
                );

            } catch (RuntimeException e) {
                log.warn(
                        "Falha ao armazenar resposta no cache exato: {}",
                        e.getMessage()
                );
            }
        }

        /*
         * 2. CONVERSA LIVRE
         *
         * Não grava no cache semântico.
         *
         * A chave exata da conversa livre deve ser gerada por:
         *
         * formatter.gerarChaveCacheLivre(
         *     mensagem,
         *     fontesLegislativas
         * );
         */
        if (questaoId == null) {
            return;
        }

        /*
         * 3. CACHE SEMÂNTICO DE QUESTÕES OAB
         */
        try {
            semanticCache.armazenar(
                    mensagem,
                    resposta,
                    questaoId
            );

            log.debug(
                    "Resposta encaminhada ao cache semântico (questao={}).",
                    questaoId
            );

        } catch (RuntimeException e) {
            log.warn(
                    "Falha ao armazenar resposta no cache semântico: {}",
                    e.getMessage()
            );
        }
    }

    // =========================================================
    // VALIDAÇÕES
    // =========================================================

    private static boolean chaveValida(String chave) {
        return chave != null && !chave.isBlank();
    }

    private static boolean mensagemValida(String mensagem) {
        return mensagem != null && !mensagem.isBlank();
    }

    private static boolean respostaValida(String resposta) {
        return resposta != null && !resposta.isBlank();
    }
}
