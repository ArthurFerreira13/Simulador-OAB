package com.exame.ordem.legislacao.dto;

import java.time.LocalDate;

/**
 * A legislação só recupera a lei pedida. Filtrar por disciplina não é responsabilidade deste módulo
 * (leis não têm disciplina): fica com o Tutor e o módulo de Questões.
 *
 * @param pergunta       texto do aluno (obrigatório, até 1000 caracteres)
 * @param dataReferencia {@code null} = versão atual publicada. Data passada ainda não é suportada
 *                       (as versões não têm vigência histórica) e devolve
 *                       {@link MotivoFalha#HISTORICO_NAO_SUPORTADO}.
 * @param limite         de 1 a 200 trechos (teto do total devolvido; a parte de busca textual tem teto próprio no
 *                       serviço, para uma pergunta aberta não pedir centenas de trechos ao banco)
 */
public record ContextoConsultaLegislacao(
        String pergunta,
        LocalDate dataReferencia,
        int limite
) {
    public ContextoConsultaLegislacao {
        if (pergunta == null || pergunta.isBlank()) {
            throw new IllegalArgumentException("pergunta é obrigatória");
        }
        if (pergunta.length() > 1000) {
            throw new IllegalArgumentException("pergunta excede 1000 caracteres");
        }
        if (limite < 1 || limite > 200) {
            throw new IllegalArgumentException("limite deve estar entre 1 e 200");
        }
    }
}