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
import java.util.regex.Pattern;

@Service
public class DeterministicBotService {

    private static final Logger log = LoggerFactory.getLogger(DeterministicBotService.class);

    // Regex para saber se o aluno pediu um artigo especificamente
    private static final Pattern PADRAO_ARTIGO = Pattern.compile("(?i)\\b(art\\.?|artigo)\\s*\\d+");

    private final LegislacaoConsulta legislacaoConsulta;

    DeterministicBotService(LegislacaoConsulta legislacaoConsulta) {
        this.legislacaoConsulta = legislacaoConsulta;
    }

    // VOLTAMOS PARA STRING PURO
    public ResultadoBot tentarResolver(String pergunta) {

        // Se a pergunta não pede um artigo específico, o BOT ignora e deixa o LLM responder
        if (!PADRAO_ARTIGO.matcher(pergunta).find()) {
            log.debug("BOT ignorado: pergunta não solicita artigo específico.");
            return ResultadoBot.naoResolvido();
        }

        log.debug("BOT tentando resolver pergunta: {}", pergunta);

        var contexto = new ContextoConsultaLegislacao(pergunta, null, 20, null);

        try {
            ResultadoLegislacao resultado = legislacaoConsulta.buscar(contexto);

            if (!resultado.baseSuficiente() || resultado.trechos().isEmpty()) {
                log.debug("BOT não encontrou base suficiente.");
                return ResultadoBot.naoResolvido();
            }

            double confianca = resultado.trechos().stream().anyMatch(TrechoNormativo::exato) ? 1.0 : 0.7;
            RespostaBotDto respostaDto = montarRespostaEstruturada(resultado.trechos());

            return new ResultadoBot(ResultadoBot.Status.RESOLVIDO, respostaDto, resultado.trechos(), confianca);

        } catch (Exception e) {
            log.warn("Erro no BOT determinístico ao buscar legislação: {}", e.getMessage());
            return ResultadoBot.naoResolvido();
        }
    }

    private RespostaBotDto montarRespostaEstruturada(List<TrechoNormativo> trechos) {
        TrechoNormativo principal = trechos.get(0);
        String textoCaput = "";
        List<RespostaBotDto.DispositivoDto> dispositivos = new ArrayList<>();

        for (TrechoNormativo t : trechos) {
            if (t.texto() == null || t.texto().isBlank()) continue;

            String textoLimpo = t.texto().trim();

            if (textoLimpo.startsWith("§")) {
                int espaco = textoLimpo.indexOf(" ");
                if (espaco > 0) {
                    dispositivos.add(new RespostaBotDto.DispositivoDto("PARAGRAFO",
                            textoLimpo.substring(0, espaco),
                            textoLimpo.substring(espaco + 1)));
                }
            } else if (textoLimpo.matches("^[IVXLCDM]+\\s*-.*")) {
                int hifen = textoLimpo.indexOf("-");
                dispositivos.add(new RespostaBotDto.DispositivoDto("INCISO",
                        textoLimpo.substring(0, hifen).trim(),
                        textoLimpo.substring(hifen + 1).trim()));
            } else if (textoLimpo.matches("^[a-z]\\)\\s*.*")) {
                int parenteses = textoLimpo.indexOf(")");
                dispositivos.add(new RespostaBotDto.DispositivoDto("ALINEA",
                        textoLimpo.substring(0, parenteses + 1).trim(),
                        textoLimpo.substring(parenteses + 1).trim()));
            } else {
                if (textoCaput.isEmpty()) textoCaput = textoLimpo;
                else textoCaput += "\n" + textoLimpo;
            }
        }

        return new RespostaBotDto(principal.nomeNorma(), principal.referencia(), principal.caminhoHierarquico(),
                textoCaput, dispositivos, principal.situacao().verificada() ? principal.situacao().name() : "NAO_VERIFICADO", principal.fonteUrl());
    }
}