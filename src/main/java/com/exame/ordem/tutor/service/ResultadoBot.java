package com.exame.ordem.tutor.service;

import com.exame.ordem.legislacao.dto.TrechoNormativo;
import com.exame.ordem.tutor.dto.RespostaBotDto;

import java.util.List;

public record ResultadoBot(
        Status status,
        RespostaBotDto respostaEstruturada, // <--- Mudou aqui
        List<TrechoNormativo> fontes,
        double confianca,
        String avisoLegislacao // ResultadoLegislacao#aviso(): segue ao prompt do LLM (pode ser null)
) {
    public enum Status {
        RESOLVIDO, NAO_RESOLVIDO, AMBIGUO
    }

    /** Sem aviso da consulta. */
    public ResultadoBot(Status status, RespostaBotDto respostaEstruturada,
                        List<TrechoNormativo> fontes, double confianca) {
        this(status, respostaEstruturada, fontes, confianca, null);
    }

    public static ResultadoBot naoResolvido() {
        return new ResultadoBot(Status.NAO_RESOLVIDO, null, List.of(), 0.0);
    }

    /**
     * O BOT não respondeu sozinho, mas recuperou trechos que o LLM deve usar como base
     * (busca textual, artigo truncado, mais de um artigo citado).
     */
    public static ResultadoBot naoResolvidoComFontes(List<TrechoNormativo> fontes) {
        return naoResolvidoComFontes(fontes, null);
    }

    /** Como acima, levando o aviso da consulta (recorte, artigo sem texto, não vigentes) ao LLM. */
    public static ResultadoBot naoResolvidoComFontes(List<TrechoNormativo> fontes, String avisoLegislacao) {
        return new ResultadoBot(Status.NAO_RESOLVIDO, null,
                fontes == null ? List.of() : List.copyOf(fontes), 0.0, avisoLegislacao);
    }
}