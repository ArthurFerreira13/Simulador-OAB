package com.exame.ordem.tutor.service;

import dev.langchain4j.model.output.FinishReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class TutorStreamingLlm {

    private static final Logger log = LoggerFactory.getLogger(TutorStreamingLlm.class);

    private static final String AVISO_IA =
            "\n\n---\n⚠️ **Aviso:** Esta resposta foi gerada por Inteligência Artificial e pode conter imprecisões. Para conceitos críticos, confirme sempre nos materiais oficiais ou na legislação.";

    private static final String MSG_ERRO =
            "Explicação extra indisponível, mas o gabarito acima está correto.";

    private final TutorAiAssistant aiAssistant;
    private final TutorCacheFacade cache;
    private final SseEventWriter sseEventWriter;

    TutorStreamingLlm(TutorAiAssistant aiAssistant,
                      TutorCacheFacade cache,
                      SseEventWriter sseEventWriter) {
        this.aiAssistant = aiAssistant;
        this.cache = cache;
        this.sseEventWriter = sseEventWriter;
    }

    void iniciar(SessaoSse sessao, CotaSessao cota, String prompt,
                 String chaveCache, Integer questaoId, String mensagem) {
        var acumulador = new StringBuilder();

        aiAssistant.conversar(prompt)
                .onPartialResponse(token -> {
                    // VERIFICAÇÃO #0 — diagnóstico do espaço líder.
                    // "[ entre]" -> o espaço morre entre o callback e o SSE (rever SessaoSse).
                    // "[entre]"  -> morre antes do callback (LlmRouter ou provedor de chat).
                    log.debug("TOKEN_BRUTO>[{}]<", token);

                    cota.registrarToken();
                    acumulador.append(token);
                    enviarDelta(sessao, token);
                })
                .onCompleteResponse(response -> {
                    int tokens = response.tokenUsage() != null
                            ? response.tokenUsage().totalTokenCount() : 0;
                    cota.confirmarConsumo(tokens);

                    FinishReason motivo = response.finishReason();
                    boolean terminouNormalmente = motivo == null || motivo == FinishReason.STOP;
                    boolean sessaoAberta = !sessao.isEncerrada();

                    if (sessaoAberta) {
                        enviarDelta(sessao, AVISO_IA);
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

                    if (!sessao.isEncerrada()) {
                        sessao.comEmitter(em -> sseEventWriter.enviarError(em, MSG_ERRO));
                    }

                    sessao.concluirSemEvento();
                })
                .start();
    }

    /**
     * Envia um delta como JSON via SseEventWriter.
     * O escape JSON preserva "\n" e o espaço líder do token;
     * sem ele, um token contendo "\ndata:" quebraria o parser SSE.
     */
    private void enviarDelta(SessaoSse sessao, String token) {
        if (sessao.isEncerrada()) {
            return;
        }
        sessao.comEmitter(em -> sseEventWriter.enviarDelta(em, token));
    }
}