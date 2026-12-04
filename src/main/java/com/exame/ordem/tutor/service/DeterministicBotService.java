package com.exame.ordem.tutor.service;

import com.exame.ordem.legislacao.LegislacaoConsulta;
import com.exame.ordem.legislacao.dto.ContextoConsultaLegislacao;
import com.exame.ordem.legislacao.dto.ResultadoLegislacao;
import com.exame.ordem.legislacao.dto.TrechoNormativo;
import com.exame.ordem.tutor.dto.RespostaBotDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * BOT determinístico: roda SEMPRE antes do LLM.
 *
 * <p>Só responde (RESOLVIDO) quando a legislação publicada resolve uma referência exata
 * (ex.: "art. 5º da CF") e o artigo veio completo. Em qualquer outro caso devolve
 * NAO_RESOLVIDO e o chamador envia a pergunta ao LLM (com os trechos recuperados em
 * {@code fontes()}, quando houver):
 * <ul>
 *   <li>sem base, sem trechos ou erro na consulta;</li>
 *   <li>só busca textual (sem referência exata);</li>
 *   <li>artigo truncado pelo limite de trechos (texto incompleto nunca é apresentado como lei);</li>
 *   <li>mais de um artigo citado (a resposta estruturada é de um artigo só).</li>
 * </ul>
 */
@Service
public class DeterministicBotService {

    private static final Logger log = LoggerFactory.getLogger(DeterministicBotService.class);

    /** Máximo aceito por {@link ContextoConsultaLegislacao} (1 a 20). */
    private static final int LIMITE_TRECHOS = 20;

    private final LegislacaoConsulta legislacaoConsulta;

    DeterministicBotService(LegislacaoConsulta legislacaoConsulta) {
        this.legislacaoConsulta = legislacaoConsulta;
    }

    public ResultadoBot tentarResolver(String pergunta) {
        if (pergunta == null || pergunta.isBlank()) {
            return ResultadoBot.naoResolvido();
        }

        log.debug("BOT tentando resolver pergunta: {}", pergunta);

        try {
            // Dentro do try: pergunta > 1000 caracteres lança IllegalArgumentException e deve cair no LLM.
            var contexto = new ContextoConsultaLegislacao(pergunta, null, LIMITE_TRECHOS, null);
            ResultadoLegislacao resultado = legislacaoConsulta.buscar(contexto);

            if (!resultado.baseSuficiente() || resultado.trechos().isEmpty()) {
                log.debug("BOT sem base suficiente. Encaminhando ao LLM.");
                return ResultadoBot.naoResolvido();
            }

            // A consulta pode anexar trechos de busca textual depois dos exatos: só os exatos entram.
            List<TrechoNormativo> exatos = resultado.trechos().stream()
                    .filter(TrechoNormativo::exato)
                    .toList();

            // Nos três casos abaixo o BOT não responde, mas entrega os trechos ao LLM como base.
            if (exatos.isEmpty()) {
                log.debug("BOT sem resolução exata de referência. Encaminhando ao LLM com {} fonte(s).",
                        resultado.trechos().size());
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos());
            }

            if (foiTruncado(exatos, resultado.aviso())) {
                log.debug("BOT: artigo truncado pelo limite de trechos. Encaminhando ao LLM com as fontes.");
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos());
            }

            if (citaMaisDeUmArtigo(exatos)) {
                log.debug("BOT: mais de um artigo citado. Encaminhando ao LLM com as fontes.");
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos());
            }

            RespostaBotDto resposta = montarRespostaEstruturada(exatos);
            return new ResultadoBot(ResultadoBot.Status.RESOLVIDO, resposta, exatos, 1.0);

        } catch (Exception e) {
            log.warn("Erro no BOT determinístico ao buscar legislação: {}", e.getMessage());
            return ResultadoBot.naoResolvido();
        }
    }

    /** Atingiu o teto de trechos exatos, ou a consulta avisou que limitou o resultado. */
    private static boolean foiTruncado(List<TrechoNormativo> exatos, String aviso) {
        return exatos.size() >= LIMITE_TRECHOS
                || (aviso != null && aviso.contains("Resultado limitado"));
    }

    /** "Art. 5º, XI" -> raiz "Art. 5º". Mais de uma raiz distinta = mais de um artigo. */
    private static boolean citaMaisDeUmArtigo(List<TrechoNormativo> exatos) {
        return exatos.stream()
                .map(t -> t.referencia() == null ? "" : t.referencia().split(",")[0].trim())
                .filter(r -> !r.isEmpty())
                .distinct()
                .count() > 1;
    }

    private RespostaBotDto montarRespostaEstruturada(List<TrechoNormativo> trechos) {
        TrechoNormativo principal = trechos.get(0);
        StringBuilder caput = new StringBuilder();
        List<RespostaBotDto.DispositivoDto> dispositivos = new ArrayList<>();

        for (TrechoNormativo t : trechos) {
            if (t.texto() == null || t.texto().isBlank()) continue;

            String texto = t.texto().trim();

            if (texto.startsWith("§")) {
                int espaco = texto.indexOf(' ');
                if (espaco > 0) {
                    dispositivos.add(new RespostaBotDto.DispositivoDto("PARAGRAFO",
                            texto.substring(0, espaco), texto.substring(espaco + 1)));
                }
            } else if (texto.matches("^[IVXLCDM]+\\s*-.*")) {
                int hifen = texto.indexOf('-');
                dispositivos.add(new RespostaBotDto.DispositivoDto("INCISO",
                        texto.substring(0, hifen).trim(), texto.substring(hifen + 1).trim()));
            } else if (texto.matches("^[a-z]\\)\\s*.*")) {
                int parenteses = texto.indexOf(')');
                dispositivos.add(new RespostaBotDto.DispositivoDto("ALINEA",
                        texto.substring(0, parenteses + 1).trim(), texto.substring(parenteses + 1).trim()));
            } else {
                if (!caput.isEmpty()) caput.append('\n');
                caput.append(texto);
            }
        }

        return new RespostaBotDto(
                principal.nomeNorma(),
                principal.referencia(),
                principal.caminhoHierarquico(),
                caput.toString(),
                dispositivos,
                principal.situacao().verificada() ? principal.situacao().name() : "NAO_VERIFICADO",
                principal.fonteUrl());
    }
}