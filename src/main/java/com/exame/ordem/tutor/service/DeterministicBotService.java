package com.exame.ordem.tutor.service;

import com.exame.ordem.legislacao.LegislacaoConsulta;
import com.exame.ordem.legislacao.dto.ContextoConsultaLegislacao;
import com.exame.ordem.legislacao.dto.MotivoFalha;
import com.exame.ordem.legislacao.dto.ResultadoLegislacao;
import com.exame.ordem.legislacao.dto.SituacaoVigencia;
import com.exame.ordem.legislacao.dto.TrechoNormativo;
import com.exame.ordem.tutor.dto.RespostaBotDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BOT determinístico: roda SEMPRE antes do LLM.
 *
 * <p>Só responde (RESOLVIDO) quando a legislação publicada resolve uma referência exata
 * (ex.: "art. 5º da CF") e o artigo veio completo. Em qualquer outro caso devolve
 * NAO_RESOLVIDO e o chamador envia a pergunta ao LLM (com os trechos recuperados em
 * {@code fontes()}, quando houver):
 * <ul>
 *   <li>sem base e sem trechos, ou erro na consulta (nada a entregar ao LLM);</li>
 *   <li>base fraca ({@code EVIDENCIA_FRACA}) ou só trechos não vigentes
 *       ({@code SOMENTE_NAO_VIGENTES}): os trechos seguem ao LLM como contexto, com a situação de
 *       cada um, e nunca como resposta pronta;</li>
 *   <li>só busca textual (sem referência exata);</li>
 *   <li>artigo truncado pelo limite de trechos (texto incompleto nunca é apresentado como lei);</li>
 *   <li>artigo citado sem texto na base (a resposta estruturada ficaria sem parte do que foi pedido);</li>
 *   <li>algum trecho exato REVOGADO/VETADO (a resposta estruturada só traz texto vigente);</li>
 *   <li>mais de um artigo citado, mesmo que em normas diferentes (a resposta estruturada é de um
 *       artigo só).</li>
 * </ul>
 */
@Service
public class DeterministicBotService {

    private static final Logger log = LoggerFactory.getLogger(DeterministicBotService.class);

    /**
     * Máximo aceito por {@link ContextoConsultaLegislacao} (1 a 200). O BOT não gasta LLM, então pede
     * o artigo inteiro; só acima disso o resultado é tratado como truncado e vai ao LLM.
     */
    private static final int LIMITE_TRECHOS = 200;

    // DOTALL: o texto vindo do Planalto pode ter quebra de linha no meio do dispositivo.
    /** "§ 1º texto", "§ 2º-A texto", "Parágrafo único. texto". Grupo 1 = rótulo, grupo 2 = texto. */
    private static final Pattern PARAGRAFO = Pattern.compile(
            "^(§\\s*\\d+[ºo°]?(?:\\s*-\\s*[A-Z])?|Parágrafo único)\\.?\\s*[-–—]?\\s*(.*)$", Pattern.DOTALL);

    /** "VII - texto", "VII-A - texto". Grupo 1 = numeral, grupo 2 = texto. */
    private static final Pattern INCISO = Pattern.compile(
            "^([IVXLCDM]+(?:\\s*-\\s*[A-Z])?)\\s*[-–—]\\s*(.*)$", Pattern.DOTALL);

    /** "a) texto". Grupo 1 = rótulo com parêntese, grupo 2 = texto. */
    private static final Pattern ALINEA = Pattern.compile("^([a-z]\\))\\s*(.*)$", Pattern.DOTALL);

    /** "Art. 4o" (formato do Planalto) no início do texto: o "o" vira "º". */
    private static final Pattern ART_ORDINAL_O = Pattern.compile("^(Art\\.\\s*\\d+(?:\\s*-\\s*[A-Z])?)o\\b");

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
            var contexto = new ContextoConsultaLegislacao(pergunta, null, LIMITE_TRECHOS);
            ResultadoLegislacao resultado = legislacaoConsulta.buscar(contexto);

            if (!resultado.baseSuficiente() || resultado.trechos().isEmpty()) {
                return semBase(resultado);
            }

            // A consulta pode anexar trechos de busca textual depois dos exatos: só os exatos entram.
            List<TrechoNormativo> exatos = resultado.trechos().stream()
                    .filter(TrechoNormativo::exato)
                    .toList();

            // Nos casos abaixo o BOT não responde, mas entrega os trechos ao LLM como base.
            if (exatos.isEmpty()) {
                log.debug("BOT sem resolução exata de referência. Encaminhando ao LLM com {} fonte(s).",
                        resultado.trechos().size());
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos(), resultado.aviso());
            }

            if (foiTruncado(exatos, resultado.aviso())) {
                log.debug("BOT: artigo truncado pelo limite de trechos. Encaminhando ao LLM com as fontes.");
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos(), resultado.aviso());
            }

            if (citouArtigoSemTexto(resultado.aviso())) {
                log.debug("BOT: artigo citado sem texto na base. Encaminhando ao LLM com as fontes.");
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos(), resultado.aviso());
            }

            if (exatos.stream().anyMatch(DeterministicBotService::naoVigente)) {
                log.debug("BOT: trecho exato não vigente (revogado/vetado). Encaminhando ao LLM com as fontes.");
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos(), resultado.aviso());
            }

            if (citaMaisDeUmArtigo(exatos)) {
                log.debug("BOT: mais de um artigo citado. Encaminhando ao LLM com as fontes.");
                return ResultadoBot.naoResolvidoComFontes(resultado.trechos(), resultado.aviso());
            }

            RespostaBotDto resposta = montarRespostaEstruturada(exatos);
            return new ResultadoBot(ResultadoBot.Status.RESOLVIDO, resposta, exatos, 1.0);

        } catch (Exception e) {
            log.warn("Erro no BOT determinístico ao buscar legislação: {}", e.getMessage());
            return ResultadoBot.naoResolvido();
        }
    }

    /**
     * Sem base suficiente. Com contexto útil (base fraca ou só não vigentes) os trechos vão ao LLM,
     * que os recebe com a situação de cada um; nos demais motivos não há o que entregar.
     */
    private static ResultadoBot semBase(ResultadoLegislacao resultado) {
        MotivoFalha motivo = resultado.motivoFalha();
        boolean contextoUtil = !resultado.trechos().isEmpty()
                && (motivo == MotivoFalha.SOMENTE_NAO_VIGENTES || motivo == MotivoFalha.EVIDENCIA_FRACA);
        log.debug("BOT sem base suficiente ({}). Encaminhando ao LLM{}.", motivo,
                contextoUtil ? " com " + resultado.trechos().size() + " trecho(s) de contexto" : "");
        // Sem contexto útil os trechos não seguem, mas o aviso sim: é ele que informa ao LLM, por
        // exemplo, que o artigo citado não tem texto na base e não deve ser descrito de memória.
        return ResultadoBot.naoResolvidoComFontes(contextoUtil ? resultado.trechos() : List.of(),
                resultado.aviso());
    }

    /** Situação verificada e diferente de VIGENTE. UNKNOWN não entra: segue como "NAO_VERIFICADO". */
    private static boolean naoVigente(TrechoNormativo t) {
        return t.situacao().verificada() && t.situacao() != SituacaoVigencia.VIGENTE;
    }

    /** Atingiu o teto de trechos exatos, ou a consulta avisou que limitou o resultado. */
    private static boolean foiTruncado(List<TrechoNormativo> exatos, String aviso) {
        return exatos.size() >= LIMITE_TRECHOS
                || (aviso != null && aviso.contains(ResultadoLegislacao.AVISO_RESULTADO_LIMITADO));
    }

    /** A consulta avisou que algum artigo citado não tem texto na base. */
    private static boolean citouArtigoSemTexto(String aviso) {
        return aviso != null && aviso.contains(ResultadoLegislacao.AVISO_ARTIGO_SEM_TEXTO);
    }

    /**
     * "Art. 5º, XI" -> raiz "Art. 5º". A raiz é considerada junto com a norma: "art. 5º da CF" e
     * "art. 5º do CP" são dois artigos, mesmo com a mesma numeração.
     */
    private static boolean citaMaisDeUmArtigo(List<TrechoNormativo> exatos) {
        return exatos.stream()
                .filter(t -> t.referencia() != null && !t.referencia().isBlank())
                .map(t -> t.nomeNorma() + "|" + t.referencia().split(",")[0].trim())
                .distinct()
                .count() > 1;
    }

    private RespostaBotDto montarRespostaEstruturada(List<TrechoNormativo> trechos) {
        TrechoNormativo principal = trechos.get(0);
        StringBuilder caput = new StringBuilder();
        List<RespostaBotDto.DispositivoDto> dispositivos = new ArrayList<>();

        for (TrechoNormativo t : trechos) {
            if (t.texto() == null || t.texto().isBlank()) continue;

            // Quebras de linha do Planalto no meio da frase viram espaço.
            String texto = t.texto().trim().replaceAll("\\s+", " ");

            Matcher paragrafo = PARAGRAFO.matcher(texto);
            Matcher inciso = INCISO.matcher(texto);
            Matcher alinea = ALINEA.matcher(texto);

            if (paragrafo.matches()) {
                dispositivos.add(new RespostaBotDto.DispositivoDto("PARAGRAFO",
                        ordinal(paragrafo.group(1)), paragrafo.group(2).trim()));
            } else if (inciso.matches()) {
                dispositivos.add(new RespostaBotDto.DispositivoDto("INCISO",
                        inciso.group(1).replaceAll("\\s+", ""), inciso.group(2).trim()));
            } else if (alinea.matches()) {
                dispositivos.add(new RespostaBotDto.DispositivoDto("ALINEA",
                        alinea.group(1), alinea.group(2).trim()));
            } else {
                if (!caput.isEmpty()) caput.append('\n');
                caput.append(ART_ORDINAL_O.matcher(texto).replaceFirst("$1º"));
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

    /** "§ 1o" -> "§ 1º" (o Planalto grava o ordinal com "o"). */
    private static String ordinal(String rotulo) {
        return rotulo.replaceAll("(?<=\\d)[o°]\\b", "º").trim();
    }
}