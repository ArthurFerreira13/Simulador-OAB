package com.exame.ordem.legislacao.dto;

/** Por que a consulta não tem base suficiente. O chamador decide como reagir a cada caso. */
public enum MotivoFalha {

    /** Nenhum trecho publicado foi recuperado para a pergunta. */
    SEM_TRECHOS,

    /**
     * A pergunta pede o texto numa data passada. As versões não têm data de vigência
     * (data_inicio_vigencia/data_fim_vigencia nulas), então a consulta histórica não é suportada.
     */
    HISTORICO_NAO_SUPORTADO,

    /** Só foram achados trechos REVOGADO/VETADO: existem como contexto, mas não como fundamento vigente. */
    SOMENTE_NAO_VIGENTES,

    /** Há trechos, mas só por busca textual de relevância baixa: não sustentam uma citação. */
    EVIDENCIA_FRACA
}