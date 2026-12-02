package com.exame.ordem.tutor.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ConversaRequest(
        // O questaoId agora é OPCIONAL. Se for nulo, o BOT entra em ação na conversa livre.
        Integer questaoId,

        @NotBlank(message = "A mensagem não pode estar vazia")
        @Size(max = 1000, message = "A mensagem deve ter no máximo 1000 caracteres")
        String mensagem
) {}