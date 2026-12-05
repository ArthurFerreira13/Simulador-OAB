package com.exame.ordem.legislacao.dto;

import java.util.List;

/**
 * @param baseSuficiente false = não há evidência suficiente: o tutor deve se abster ou informar a
 *                       limitação em vez de citar de memória
 * @param aviso          explicação para o chamador (por que não há base; ressalvas dos trechos)
 * @param motivoFalha    preenchido se, e somente se, {@code baseSuficiente} for false. Mesmo sem base,
 *                       {@code trechos} pode trazer contexto (ex.: trechos revogados), que não deve
 *                       ser apresentado como fundamento vigente.
 */
public record ResultadoLegislacao(
        List<TrechoNormativo> trechos,
        boolean baseSuficiente,
        String aviso,
        MotivoFalha motivoFalha
) {

    /**
     * Marcador presente no aviso quando a consulta cortou o resultado no limite de trechos.
     * Quem consome o aviso (BOT, prompt do tutor) procura por este texto: não o altere sem ajustar
     * os consumidores.
     */
    public static final String AVISO_RESULTADO_LIMITADO = "Resultado limitado";

    /**
     * Marcador presente no aviso quando o aluno citou um artigo e a base não tem texto para ele
     * (norma não ingerida ou artigo inexistente). Com este marcador a resposta estruturada do BOT
     * ficaria incompleta, então o caso vai ao LLM com o aviso.
     */
    public static final String AVISO_ARTIGO_SEM_TEXTO = "sem texto na base";

    public ResultadoLegislacao {
        trechos = trechos == null ? List.of() : List.copyOf(trechos);
        if (baseSuficiente && motivoFalha != null) {
            throw new IllegalArgumentException("motivoFalha só vale quando baseSuficiente é false");
        }
        if (!baseSuficiente && motivoFalha == null) {
            throw new IllegalArgumentException("motivoFalha é obrigatório quando baseSuficiente é false");
        }
    }

    public static ResultadoLegislacao comBase(List<TrechoNormativo> trechos, String aviso) {
        return new ResultadoLegislacao(trechos, true, aviso, null);
    }

    public static ResultadoLegislacao semBase(MotivoFalha motivo, String aviso) {
        return new ResultadoLegislacao(List.of(), false, aviso, motivo);
    }

    /** Sem base, mas com trechos de contexto (ex.: só revogados) para o chamador mostrar com ressalva. */
    public static ResultadoLegislacao semBaseComContexto(MotivoFalha motivo, List<TrechoNormativo> contexto,
                                                         String aviso) {
        return new ResultadoLegislacao(contexto, false, aviso, motivo);
    }
}