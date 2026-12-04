package com.exame.ordem.tutor.service;

import com.exame.ordem.legislacao.dto.TrechoNormativo;
import com.exame.ordem.tutor.dto.RespostaBotDto;

import java.util.List;

public record ResultadoBot(
        Status status,
        RespostaBotDto respostaEstruturada, // <--- Mudou aqui
        List<TrechoNormativo> fontes,
        double confianca
) {
    public enum Status {
        RESOLVIDO, NAO_RESOLVIDO, AMBIGUO
    }

    public static ResultadoBot naoResolvido() {
        return new ResultadoBot(Status.NAO_RESOLVIDO, null, List.of(), 0.0);
    }

    /**
     * O BOT não respondeu sozinho, mas recuperou trechos que o LLM deve usar como base
     * (busca textual, artigo truncado, mais de um artigo citado).
     */
    public static ResultadoBot naoResolvidoComFontes(List<TrechoNormativo> fontes) {
        return new ResultadoBot(Status.NAO_RESOLVIDO, null,
                fontes == null ? List.of() : List.copyOf(fontes), 0.0);
    }
}