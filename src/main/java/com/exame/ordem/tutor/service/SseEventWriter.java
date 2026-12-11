package com.exame.ordem.tutor.service;

import com.exame.ordem.questoes.ia.FonteRag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

@Component
public class SseEventWriter {

    private static final Logger log = LoggerFactory.getLogger(SseEventWriter.class);
    private final ObjectMapper objectMapper;

    public SseEventWriter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ---------- meta ----------
    public void enviarMeta(SseEmitter emitter, List<FonteRag> fontes) {
        var itens = fontes.stream()
                .map(f -> new FonteMetaItem(
                        f.alternativaId(),
                        f.questaoId(),
                        normalizarLetra(f.letra()),
                        f.origem().name()
                ))
                .toList();

        enviar(emitter, "meta",
                new MetaPayload(itens.isEmpty(), itens.size(), itens));
    }

    // ---------- delta (token do LLM ou trecho cacheado) ----------
    public void enviarDelta(SseEmitter emitter, String texto) {
        enviar(emitter, "delta", new DeltaPayload(texto));
    }

    // ---------- resposta (bloco oficial, bot determinístico, avisos) ----------
    public void enviarResposta(SseEmitter emitter, String markdown) {
        enviar(emitter, "resposta", new RespostaPayload(markdown));
    }

    // ---------- error ----------
    public void enviarError(SseEmitter emitter, String mensagem) {
        enviar(emitter, "error", new ErrorPayload(mensagem));
    }

    // ---------- completed ----------
    public void enviarCompleted(SseEmitter emitter) {
        enviar(emitter, "completed", new CompletedPayload());
    }

    // ---------- núcleo ----------
    private void enviar(SseEmitter emitter, String evento, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            emitter.send(SseEmitter.event().name(evento).data(json));
        } catch (Exception e) {
            // Jackson 3: JacksonException é unchecked; o catch largo
            // também cobre IOException do emitter (cliente desconectado).
            log.debug("Falha ao enviar evento {} (cliente desconectado?): {}",
                    evento, e.getMessage());
        }
    }

    private static String normalizarLetra(String letra) {
        return letra != null && letra.matches("[A-Za-z]") ? letra : null;
    }

    // ---------- payloads ----------
    private record MetaPayload(boolean semFonte, int quantidade, List<FonteMetaItem> fontes) {}
    private record FonteMetaItem(Long alternativaId, Integer questaoId, String letra, String origem) {}

    private record DeltaPayload(String texto) {}
    private record RespostaPayload(String markdown) {}
    private record ErrorPayload(String mensagem) {}
    private record CompletedPayload() {}
}