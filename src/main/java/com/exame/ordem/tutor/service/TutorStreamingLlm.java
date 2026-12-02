package com.exame.ordem.tutor.service;

import dev.langchain4j.model.output.FinishReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class TutorStreamingLlm {

    private static final Logger log = LoggerFactory.getLogger(TutorStreamingLlm.class);

    private static final String MSG_ERRO =
            "{\"mensagem\":\"Explicação extra indisponível, mas o gabarito acima está correto.\"}";

    private static final String AVISO_IA =
            "\n\n---\n⚠️ **Aviso:** Esta resposta foi gerada por Inteligência Artificial e pode conter imprecisões. Para conceitos críticos, confirme sempre nos materiais oficiais ou na legislação.";

    private final TutorAiAssistant aiAssistant;
    private final TutorCacheFacade cache;

    TutorStreamingLlm(TutorAiAssistant aiAssistant, TutorCacheFacade cache) {
        this.aiAssistant = aiAssistant;
        this.cache = cache;
    }

    void iniciar(SessaoSse sessao, CotaSessao cota, String prompt,
                 String chaveCache, Integer questaoId, String mensagem) {
        var acumulador = new StringBuilder();

        aiAssistant.conversar(prompt)
                .onPartialResponse(token -> {
                    cota.registrarToken();
                    acumulador.append(token);
                    if (!sessao.isEncerrada()) {
                        sessao.enviarEventoSilencioso("delta", token);
                    }
                })
                .onCompleteResponse(response -> {
                    int tokens = response.tokenUsage() != null
                            ? response.tokenUsage().totalTokenCount() : 0;
                    cota.confirmarConsumo(tokens);

                    FinishReason motivo = response.finishReason();
                    boolean terminouNormalmente = motivo == null || motivo == FinishReason.STOP;
                    boolean sessaoAberta = !sessao.isEncerrada();

                    // Envia o aviso de IA no final do stream
                    if (sessaoAberta) {
                        sessao.enviarEventoSilencioso("delta", AVISO_IA);
                        acumulador.append(AVISO_IA);
                    }

                    boolean cacheavel = terminouNormalmente && sessaoAberta;
                    sessao.concluirComSucesso();

                    if (cacheavel) {
                        cache.armazenar(chaveCache, mensagem, acumulador.toString(), questaoId);
                    } else {
                        log.debug("Resposta não cacheada (questao={}, finishReason={}, sessaoEncerrada={})",
                                questaoId, motivo, !sessaoAberta);
                    }
                })
                .onError(error -> {
                    log.error("Falha na cascata LLM (usuario={})", cota.usuarioId(), error);
                    cota.encerrarComEstornoSeNecessario();
                    sessao.enviarEventoSilencioso("error", MSG_ERRO);
                    sessao.concluirSemEvento();
                })
                .start();
    }
}