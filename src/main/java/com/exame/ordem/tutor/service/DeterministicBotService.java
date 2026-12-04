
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
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class DeterministicBotService {

    private static final Logger log =
            LoggerFactory.getLogger(DeterministicBotService.class);

    private static final int LIMITE_TRECHOS = 20;

    /*
     * Identifica referências explícitas a artigos.
     *
     * Exemplos:
     * art. 5º
     * artigo 121
     * art. 121-A
     */
    private static final Pattern PADRAO_ARTIGO = Pattern.compile(
            "(?iu)\\b(?:art\\.?|artigo)\\s*\\d+(?:\\s*[-–]\\s*[a-z])?\\b"
    );

    /*
     * Identifica pedidos de transcrição ou consulta literal.
     *
     * Exemplos:
     * - Transcreva o art. 5º da Constituição.
     * - Qual o texto do artigo 121 do Código Penal?
     * - O que diz o art. 37 da Constituição?
     *
     * Uma pergunta que pede explicação não será respondida
     * automaticamente pelo BOT.
     */
    private static final Pattern PEDIDO_TRANSCRICAO = Pattern.compile(
            "(?isu)^"
                    + "(?=.*\\b(?:art\\.?|artigo)\\s*\\d+\\b)"
                    + "(?=.*\\b(?:"
                    + "transcreva(?:\\s+literalmente)?"
                    + "|transcrever(?:\\s+literalmente)?"
                    + "|texto(?:\\s+integral)?"
                    + "|teor"
                    + "|redação"
                    + "|conteúdo literal"
                    + "|o que diz"
                    + "|o que dispõe"
                    + "|qual o texto"
                    + ")\\b)"
                    + ".*$"
    );

    /*
     * Identifica o número do artigo em referências normativas.
     */
    private static final Pattern NUMERO_ARTIGO = Pattern.compile(
            "(?iu)\\bart(?:igo)?\\.?\\s*(\\d+(?:\\s*[-–]\\s*[a-z])?)"
    );

    /*
     * Estrutura de parágrafo:
     *
     * § 1º O texto...
     * § único O texto...
     */
    private static final Pattern PADRAO_PARAGRAFO = Pattern.compile(
            "(?iu)^§\\s*(\\d+(?:º|°)?|único)\\s*(?:[-–:]\\s*)?(.*)$"
    );

    /*
     * Estrutura alternativa de parágrafo único:
     *
     * Parágrafo único. O texto...
     */
    private static final Pattern PADRAO_PARAGRAFO_UNICO = Pattern.compile(
            "(?iu)^parágrafo\\s+único\\s*[.\\-–:]?\\s*(.*)$"
    );

    /*
     * Incisos:
     *
     * I - texto
     * IV - texto
     */
    private static final Pattern PADRAO_INCISO = Pattern.compile(
            "^([IVXLCDM]+)\\s*[-–]\\s*(.*)$",
            Pattern.CASE_INSENSITIVE
    );

    /*
     * Alíneas:
     *
     * a) texto
     * b) texto
     */
    private static final Pattern PADRAO_ALINEA = Pattern.compile(
            "^([a-z])\\)\\s*(.*)$",
            Pattern.CASE_INSENSITIVE
    );

    private final LegislacaoConsulta legislacaoConsulta;

    DeterministicBotService(LegislacaoConsulta legislacaoConsulta) {
        this.legislacaoConsulta = Objects.requireNonNull(
                legislacaoConsulta,
                "LegislacaoConsulta não pode ser nulo"
        );
    }

    // =========================================================
    // CONSULTA PRINCIPAL
    // =========================================================

    /**
     * Consulta a base de legislação para perguntas livres.
     *
     * Comportamento:
     *
     * 1. Pergunta conceitual:
     *    Recupera trechos legislativos e encaminha ao LLM.
     *
     * 2. Pergunta sobre artigo:
     *    Recupera o dispositivo e encaminha ao LLM para explicação.
     *
     * 3. Pedido de transcrição literal:
     *    Responde diretamente somente com correspondência exata
     *    e vigência verificada.
     *
     * 4. Sem base suficiente:
     *    Retorna sem fontes para que o LLM informe a limitação.
     */
    public ResultadoBot tentarResolver(String pergunta) {

        if (pergunta == null || pergunta.isBlank()) {
            return ResultadoBot.naoResolvido();
        }

        String perguntaTratada = pergunta.trim();

        if (perguntaTratada.length() > 1000) {
            log.warn(
                    "Consulta legislativa ignorada: mensagem excede 1000 caracteres."
            );

            return ResultadoBot.naoResolvido();
        }

        log.debug(
                "Iniciando consulta legislativa do Tutor."
        );

        final ResultadoLegislacao resultado;

        try {

            ContextoConsultaLegislacao contexto =
                    new ContextoConsultaLegislacao(
                            perguntaTratada,
                            null,
                            LIMITE_TRECHOS,
                            null
                    );

            resultado = legislacaoConsulta.buscar(contexto);

        } catch (Exception e) {

            log.warn(
                    "Erro na consulta legislativa do Tutor: {}",
                    e.getMessage()
            );

            return ResultadoBot.naoResolvido();
        }

        if (resultado == null
                || !resultado.baseSuficiente()
                || resultado.trechos().isEmpty()) {

            log.debug(
                    "Consulta legislativa sem base suficiente. Aviso: {}",
                    resultado == null
                            ? "Resultado não disponível"
                            : resultado.aviso()
            );

            return ResultadoBot.naoResolvido();
        }

        List<TrechoNormativo> fontes = resultado.trechos();

        /*
         * A partir daqui, os trechos recuperados podem ser usados
         * pelo TutorPromptFormatter para fundamentar a resposta do LLM.
         */

        boolean possuiReferenciaArtigo =
                PADRAO_ARTIGO.matcher(perguntaTratada).find();

        /*
         * PERGUNTA CONCEITUAL
         *
         * Exemplo:
         * "Explique o princípio da legalidade."
         *
         * O BOT não responde sozinho.
         * Retorna as fontes legislativas ao LLM.
         */
        if (!possuiReferenciaArtigo) {

            log.debug(
                    "Pergunta conceitual: {} fontes legislativas recuperadas.",
                    fontes.size()
            );

            return naoResolvidoComFontes(fontes);
        }

        /*
         * PERGUNTA SOBRE ARTIGO
         *
         * Exemplo:
         * "Explique o art. 5º da Constituição."
         *
         * Não é uma solicitação de transcrição.
         * O LLM deve explicar o dispositivo.
         */
        if (!PEDIDO_TRANSCRICAO.matcher(perguntaTratada).matches()) {

            log.debug(
                    "Pergunta sobre dispositivo legal encaminhada ao LLM."
            );

            return naoResolvidoComFontes(fontes);
        }

        /*
         * TRANSCRIÇÃO DIRETA
         *
         * Exige:
         * - Dispositivo com correspondência exata.
         * - Vigência verificada.
         * - Situação identificada como vigente.
         */
        TrechoNormativo principal = fontes.stream()
                .filter(TrechoNormativo::exato)
                .filter(DeterministicBotService::vigenciaVerificada)
                .findFirst()
                .orElse(null);

        if (principal == null) {

            log.debug(
                    "Transcrição direta não permitida: "
                            + "não foi encontrada correspondência exata vigente."
            );

            return naoResolvidoComFontes(fontes);
        }

        /*
         * Evita misturar dispositivos de artigos diferentes
         * na transcrição automática.
         */
        List<TrechoNormativo> trechosDoArtigo =
                filtrarTrechosDoMesmoArtigo(principal, fontes);

        RespostaBotDto resposta;

        try {

            resposta = montarRespostaEstruturada(
                    principal,
                    trechosDoArtigo
            );

        } catch (RuntimeException e) {

            log.warn(
                    "Erro ao estruturar o dispositivo legislativo: {}",
                    e.getMessage()
            );

            return naoResolvidoComFontes(fontes);
        }

        if (resposta == null) {
            return naoResolvidoComFontes(fontes);
        }

        log.info(
                "BOT determinístico respondeu a uma solicitação "
                        + "de transcrição legislativa com correspondência exata."
        );

        return new ResultadoBot(
                ResultadoBot.Status.RESOLVIDO,
                resposta,
                fontes,
                1.0
        );
    }

    // =========================================================
    // RETORNO COM FONTES PARA O LLM
    // =========================================================

    private ResultadoBot naoResolvidoComFontes(
            List<TrechoNormativo> fontes
    ) {

        return new ResultadoBot(
                ResultadoBot.Status.NAO_RESOLVIDO,
                null,
                fontes,
                0.0
        );
    }

    // =========================================================
    // FILTRO DE DISPOSITIVOS DO MESMO ARTIGO
    // =========================================================

    private List<TrechoNormativo> filtrarTrechosDoMesmoArtigo(
            TrechoNormativo principal,
            List<TrechoNormativo> fontes
    ) {

        String numeroPrincipal = extrairNumeroArtigo(
                principal.referencia()
        );

        if (numeroPrincipal == null) {
            numeroPrincipal = extrairNumeroArtigo(
                    principal.caminhoHierarquico()
            );
        }

        /*
         * Se não conseguirmos identificar o artigo na referência,
         * não misturamos outros trechos na transcrição.
         */
        if (numeroPrincipal == null) {
            return List.of(principal);
        }

        final String numeroReferencia = numeroPrincipal;

        List<TrechoNormativo> filtrados = fontes.stream()
                .filter(Objects::nonNull)
                .filter(t -> numeroReferencia.equals(
                        extrairNumeroArtigo(t.referencia()) != null
                                ? extrairNumeroArtigo(t.referencia())
                                : extrairNumeroArtigo(t.caminhoHierarquico())
                ))
                .toList();

        return filtrados.isEmpty()
                ? List.of(principal)
                : filtrados;
    }

    private static String extrairNumeroArtigo(String referencia) {

        if (referencia == null || referencia.isBlank()) {
            return null;
        }

        Matcher matcher = NUMERO_ARTIGO.matcher(referencia);

        if (!matcher.find()) {
            return null;
        }

        return matcher.group(1)
                .replaceAll("\\s+", "")
                .replace('–', '-')
                .toUpperCase();
    }

    // =========================================================
    // MONTAGEM DA RESPOSTA DETERMINÍSTICA
    // =========================================================

    private RespostaBotDto montarRespostaEstruturada(
            TrechoNormativo principal,
            List<TrechoNormativo> trechos
    ) {

        if (principal == null || trechos == null || trechos.isEmpty()) {
            return null;
        }

        StringBuilder textoCaput = new StringBuilder();

        List<RespostaBotDto.DispositivoDto> dispositivos =
                new ArrayList<>();

        for (TrechoNormativo trecho : trechos) {

            if (trecho == null
                    || trecho.texto() == null
                    || trecho.texto().isBlank()) {
                continue;
            }

            String texto = trecho.texto().trim();

            /*
             * PARÁGRAFO NUMERADO
             *
             * Exemplo:
             * § 1º O texto...
             */
            Matcher paragrafo = PADRAO_PARAGRAFO.matcher(texto);

            if (paragrafo.matches()) {

                adicionarDispositivo(
                        dispositivos,
                        "PARAGRAFO",
                        "§ " + paragrafo.group(1),
                        paragrafo.group(2)
                );

                continue;
            }

            /*
             * PARÁGRAFO ÚNICO
             *
             * Exemplo:
             * Parágrafo único. O texto...
             */
            Matcher paragrafoUnico =
                    PADRAO_PARAGRAFO_UNICO.matcher(texto);

            if (paragrafoUnico.matches()) {

                adicionarDispositivo(
                        dispositivos,
                        "PARAGRAFO",
                        "Parágrafo único",
                        paragrafoUnico.group(1)
                );

                continue;
            }

            /*
             * INCISOS
             */
            Matcher inciso = PADRAO_INCISO.matcher(texto);

            if (inciso.matches()) {

                adicionarDispositivo(
                        dispositivos,
                        "INCISO",
                        inciso.group(1).toUpperCase(),
                        inciso.group(2)
                );

                continue;
            }

            /*
             * ALÍNEAS
             */
            Matcher alinea = PADRAO_ALINEA.matcher(texto);

            if (alinea.matches()) {

                adicionarDispositivo(
                        dispositivos,
                        "ALINEA",
                        alinea.group(1).toLowerCase() + ")",
                        alinea.group(2)
                );

                continue;
            }

            /*
             * CAPUT OU TEXTO PRINCIPAL.
             *
             * Não descartamos textos que não se enquadrem
             * na estrutura de parágrafo, inciso ou alínea.
             */
            adicionarCaput(textoCaput, texto);
        }

        if (textoCaput.isEmpty() && dispositivos.isEmpty()) {
            return null;
        }

        String statusVigencia =
                vigenciaVerificada(principal)
                        ? principal.situacao().name()
                        : "NAO_VERIFICADO";

        return new RespostaBotDto(
                principal.nomeNorma(),
                principal.referencia(),
                principal.caminhoHierarquico(),
                textoCaput.toString(),
                List.copyOf(dispositivos),
                statusVigencia,
                principal.fonteUrl()
        );
    }

    private static void adicionarDispositivo(
            List<RespostaBotDto.DispositivoDto> dispositivos,
            String tipo,
            String identificador,
            String texto
    ) {

        if (texto == null || texto.isBlank()) {
            return;
        }

        dispositivos.add(
                new RespostaBotDto.DispositivoDto(
                        tipo,
                        identificador,
                        texto.trim()
                )
        );
    }

    private static void adicionarCaput(
            StringBuilder caput,
            String texto
    ) {

        if (texto == null || texto.isBlank()) {
            return;
        }

        if (!caput.isEmpty()) {
            caput.append('\n');
        }

        caput.append(texto);
    }

    // =========================================================
    // VALIDAÇÃO DE VIGÊNCIA
    // =========================================================

    private static boolean vigenciaVerificada(
            TrechoNormativo trecho
    ) {

        return trecho != null
                && trecho.situacao() != null
                && trecho.situacao().verificada()
                && "VIGENTE".equals(trecho.situacao().name());
    }
}
