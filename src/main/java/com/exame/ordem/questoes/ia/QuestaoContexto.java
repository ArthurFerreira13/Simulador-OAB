package com.exame.ordem.questoes.ia;

public record QuestaoContexto(
        Integer id,
        String enunciado,
        boolean anulada,
        String provaTitulo,
        Integer ano
) {}