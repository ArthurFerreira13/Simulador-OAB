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
}