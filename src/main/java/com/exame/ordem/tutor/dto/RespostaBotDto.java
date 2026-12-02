package com.exame.ordem.tutor.dto;

import java.util.List;

/**
 * DTO de retorno estruturado do BOT determinístico.
 * Separa os metadados da lei (norma, vigência, fonte) do conteúdo textual (caput e dispositivos).
 * Não contém formatação visual (Markdown/HTML) — isso é responsabilidade da camada de apresentação.
 */
public record RespostaBotDto(
        String nomeNorma,
        String referencia,
        String caminhoHierarquico,
        String textoCaput,
        List<DispositivoDto> dispositivos,
        String statusVigencia,
        String fonteUrl
) {
    public record DispositivoDto(
            String tipo,          // "PARAGRAFO", "INCISO" ou "ALINEA"
            String identificador, // Ex: "§ 1º", "I", "a)"
            String texto
    ) {}
}