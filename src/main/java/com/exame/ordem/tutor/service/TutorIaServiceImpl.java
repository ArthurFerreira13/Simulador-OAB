
package com.exame.ordem.tutor.service;

import com.exame.ordem.legislacao.dto.TrechoNormativo;
import com.exame.ordem.questoes.ia.AlternativaTutorDTO;
import com.exame.ordem.questoes.ia.FonteRag;
import com.exame.ordem.questoes.ia.QuestaoContexto;
import com.exame.ordem.questoes.ia.RagProperties;
import com.exame.ordem.questoes.ia.RagProviderResolver;
import com.exame.ordem.questoes.ia.TutorQuestaoRepository;
import com.exame.ordem.tutor.TutorAcessoNegadoException;
import com.exame.ordem.tutor.TutorIaService;
import com.exame.ordem.tutor.TutorQuestaoNaoEncontradaException;
import com.exame.ordem.tutor.config.TutorProperties;
import com.exame.ordem.tutor.dto.RespostaBotDto;
import com.exame.ordem.tutor.dto.UsoTutorResumo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URI;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

@Service
public class TutorIaServiceImpl implements TutorIaService {

    private static final Logger log =
            LoggerFactory.getLogger(TutorIaServiceImpl.class);

    private static final double CONFIANCA_MINIMA_BOT = 0.95;

    private static final int CARACTERES_POR_TOKEN = 3;

    private final RagProviderResolver ragResolver;
    private final CotaTutorTransacionalService cotaService;
    private final TutorCotaSeguro cotaSeguro;
    private final LimitesPolicy limitesPolicy;
    private final SseEventWriter sseEventWriter;
    private final TutorQuestaoRepository questaoRepository;
    private final TutorPromptFormatter formatter;
    private final TutorCacheFacade cache;
    private final TutorStreamingLlm streamingLlm;
    private final ProvedoresLlm provedoresLlm;
    private final AdmissaoSessoes admissao;
    private final RagProperties ragProps;
    private final long sseTimeoutMillis;
    private final Clock clock;
    private final DeterministicBotService bot;

    TutorIaServiceImpl(
            RagProviderResolver ragResolver,
            CotaTutorTransacionalService cotaService,
            TutorCotaSeguro cotaSeguro,
            LimitesPolicy limitesPolicy,
            SseEventWriter sseEventWriter,
            TutorQuestaoRepository questaoRepository,
            TutorPromptFormatter formatter,
            TutorCacheFacade cache,
            TutorStreamingLlm streamingLlm,
            ProvedoresLlm provedoresLlm,
            AdmissaoSessoes admissao,
            RagProperties ragProps,
            TutorProperties props,
            Clock clock,
            DeterministicBotService bot
    ) {
        this.ragResolver = Objects.requireNonNull(ragResolver);
        this.cotaService = Objects.requireNonNull(cotaService);
        this.cotaSeguro = Objects.requireNonNull(cotaSeguro);
        this.limitesPolicy = Objects.requireNonNull(limitesPolicy);
        this.sseEventWriter = Objects.requireNonNull(sseEventWriter);
        this.questaoRepository = Objects.requireNonNull(questaoRepository);
        this.formatter = Objects.requireNonNull(formatter);
        this.cache = Objects.requireNonNull(cache);
        this.streamingLlm = Objects.requireNonNull(streamingLlm);
        this.provedoresLlm = Objects.requireNonNull(provedoresLlm);
        this.admissao = Objects.requireNonNull(admissao);
        this.ragProps = Objects.requireNonNull(ragProps);
        this.sseTimeoutMillis = Objects.requireNonNull(props)
                .sse().timeout().toMillis();
        this.clock = Objects.requireNonNull(clock);
        this.bot = Objects.requireNonNull(bot);
    }

    // =========================================================
    // ENTRADA PRINCIPAL
    // =========================================================

    @Override
    public SseEmitter conversar(
            Long usuarioId,
            Integer questaoId,
            String mensagem
    ) {

        validarEntrada(usuarioId, questaoId, mensagem);

        LocalDate hoje = LocalDate.now(clock);

        var limites = limitesPolicy.para(usuarioId);

        if (limites.mensagens() <= 0 || limites.tokens() <= 0) {
            throw new TutorAcessoNegadoException(
                    "O tutor não está disponível no seu plano."
            );
        }

        /*
         * Recupera o contexto da questão antes de reservar recursos.
         * Assim, uma questão inexistente não consome cota do aluno.
         */
        final QuestaoContexto contextoQuestao =
                questaoId == null
                        ? null
                        : questaoRepository.contextoDaQuestao(questaoId)
                        .orElseThrow(() ->
                                new TutorQuestaoNaoEncontradaException(
                                        "Questão não encontrada."
                                )
                        );

        var permissao = admissao.adquirir(usuarioId);

        try {
            cotaService.reservar(
                    usuarioId,
                    hoje,
                    limites.mensagens(),
                    limites.tokens()
            );

        } catch (RuntimeException e) {
            permissao.liberar();
            throw e;
        }

        var cota = new CotaSessao(
                usuarioId,
                hoje,
                cotaSeguro,
                provedoresLlm.maxTokensResposta()
        );

        SseEmitter emitter;

        try {
            emitter = new SseEmitter(sseTimeoutMillis);

        } catch (RuntimeException e) {
            cota.estornarUmaVez();
            permissao.liberar();
            throw e;
        }

        var sessao = new SessaoSse(emitter);

        registrarCallbacks(
                emitter,
                sessao,
                cota,
                permissao
        );

        try {
            String nomeThread = questaoId == null
                    ? "tutor-sse-livre-u" + usuarioId
                    : "tutor-sse-q" + questaoId + "-u" + usuarioId;

            Thread.ofVirtual()
                    .name(nomeThread)
                    .start(() -> executarFluxoTutor(
                            sessao,
                            cota,
                            questaoId,
                            contextoQuestao,
                            mensagem
                    ));

        } catch (RuntimeException e) {

            sessao.marcarEncerrada();

            try {
                cota.estornarUmaVez();
            } finally {
                permissao.liberar();
            }

            try {
                emitter.completeWithError(e);
            } catch (RuntimeException ignored) {
                log.debug("Não foi possível concluir o emitter após falha na thread.");
            }

            throw e;
        }

        return emitter;
    }

    // =========================================================
    // VALIDAÇÃO
    // =========================================================

    private void validarEntrada(
            Long usuarioId,
            Integer questaoId,
            String mensagem
    ) {

        if (usuarioId == null || usuarioId <= 0) {
            throw new IllegalArgumentException("Usuário inválido.");
        }

        if (mensagem == null || mensagem.isBlank()) {
            throw new IllegalArgumentException(
                    "A mensagem não pode estar vazia."
            );
        }

        if (mensagem.length() > 1000) {
            throw new IllegalArgumentException(
                    "A mensagem deve ter no máximo 1000 caracteres."
            );
        }

        if (questaoId != null && questaoId <= 0) {
            throw new TutorQuestaoNaoEncontradaException(
                    "Questão não encontrada."
            );
        }
    }

    // =========================================================
    // CALLBACKS SSE
    // =========================================================

    private void registrarCallbacks(
            SseEmitter emitter,
            SessaoSse sessao,
            CotaSessao cota,
            AdmissaoSessoes.Permissao permissao
    ) {

        emitter.onCompletion(() ->
                encerrarRecursos(sessao, cota, permissao)
        );

        emitter.onError(error -> {

            log.warn(
                    "Erro na conexão SSE do Tutor: {}",
                    error.getMessage()
            );

            encerrarRecursos(sessao, cota, permissao);
        });

        emitter.onTimeout(() -> {

            log.warn("Timeout na sessão SSE do Tutor.");

            sessao.marcarEncerrada();

            try {
                cota.encerrarComEstornoSeNecessario();

            } finally {
                sessao.completarPorTimeout();
                permissao.liberar();
            }
        });
    }

    private void encerrarRecursos(
            SessaoSse sessao,
            CotaSessao cota,
            AdmissaoSessoes.Permissao permissao
    ) {

        sessao.marcarEncerrada();

        try {
            cota.encerrarComEstornoSeNecessario();

        } finally {
            permissao.liberar();
        }
    }

    // =========================================================
    // ORQUESTRAÇÃO PRINCIPAL
    // =========================================================

    private void executarFluxoTutor(
            SessaoSse sessao,
            CotaSessao cota,
            Integer questaoId,
            QuestaoContexto contextoQuestao,
            String mensagem
    ) {

        try {

            if (sessao.isEncerrada()) {
                cota.estornarUmaVez();
                return;
            }

            /*
             * CONVERSA LIVRE
             *
             * Não possui questaoId.
             * Consulta a legislação publicada e encaminha as fontes ao LLM.
             */
            if (questaoId == null) {

                executarConversaLivre(
                        sessao,
                        cota,
                        mensagem
                );

                return;
            }

            /*
             * QUESTÃO OAB
             *
             * Não chama o BOT determinístico de legislação.
             * Preserva o contexto oficial da questão.
             */
            executarQuestaoOab(
                    sessao,
                    cota,
                    questaoId,
                    contextoQuestao,
                    mensagem
            );

        } catch (Exception e) {

            log.error(
                    "Erro no Tutor IA (usuario={}, questao={})",
                    cota.usuarioId(),
                    questaoId,
                    e
            );

            cota.encerrarComEstornoSeNecessario();

            if (!sessao.isEncerrada()) {

                String mensagemErro = questaoId == null
                        ? "Ocorreu um erro ao processar sua pergunta."
                        : "Ocorreu um erro ao processar a explicação da questão.";

                avisoFinal(sessao, mensagemErro);
            }
        }
    }

    // =========================================================
    // CONVERSA LIVRE
    // =========================================================

    private void executarConversaLivre(
            SessaoSse sessao,
            CotaSessao cota,
            String mensagem
    ) throws Exception {

        /*
         * 1. Consulta legislação.
         *
         * O BOT pode retornar:
         * - RESOLVIDO: resposta determinística com evidência exata;
         * - NAO_RESOLVIDO com fontes: encaminhamento ao LLM;
         * - NAO_RESOLVIDO sem fontes: LLM sem base normativa recuperada.
         */
        ResultadoBot resultadoBot = bot.tentarResolver(mensagem);

        if (sessao.isEncerrada()) {
            cota.estornarUmaVez();
            return;
        }

        List<TrechoNormativo> fontesLegislativas =
                extrairFontesLegislativas(resultadoBot);

        /*
         * 2. Resposta determinística.
         *
         * Só ocorre quando o BOT encontrou referência exata,
         * vigência verificada e confiança suficiente.
         */
        if (podeResponderComBot(resultadoBot)) {

            log.info(
                    "BOT resolveu a consulta jurídica (confiança={}).",
                    resultadoBot.confianca()
            );

            cota.estornarUmaVez();

            sessao.comEmitter(em ->
                    sseEventWriter.enviarMeta(em, List.of())
            );

            sessao.enviarEvento(
                    "resposta",
                    formatarRespostaBotMarkdown(
                            resultadoBot.respostaEstruturada()
                    )
            );

            sessao.concluirComSucesso();

            return;
        }

        /*
         * 3. Prompt com a legislação recuperada.
         *
         * Não utiliza RAG de questões no chat livre.
         */
        String prompt = formatter.montarPromptLlmLivre(
                List.of(),
                fontesLegislativas,
                mensagem
        );

        /*
         * 4. Chave exata contextualizada.
         *
         * Inclui a identidade e o conteúdo dos trechos legislativos.
         */
        String chaveCache = formatter.gerarChaveCacheLivre(
                mensagem,
                fontesLegislativas
        );

        /*
         * 5. Cache.
         *
         * O TutorCacheFacade atualizado só permite cache exato
         * para conversas livres, sem cache semântico compartilhado.
         */
        var respostaCache = cache.buscar(
                chaveCache,
                mensagem,
                null
        );

        if (respostaCache.isPresent()) {

            log.debug(
                    "Cache exato encontrado para conversa livre."
            );

            if (sessao.isEncerrada()) {
                cota.estornarUmaVez();
                return;
            }

            cota.estornarUmaVez();

            sessao.comEmitter(em ->
                    sseEventWriter.enviarMeta(em, List.of())
            );

            sessao.enviarEvento(
                    "delta",
                    respostaCache.get()
            );

            sessao.concluirComSucesso();

            return;
        }

        if (sessao.isEncerrada()) {
            cota.estornarUmaVez();
            return;
        }

        /*
         * 6. Envia o prompt ao LLM.
         *
         * A resposta poderá utilizar somente as fontes recuperadas
         * ou explicar conceitos gerais sem inventar citações.
         */
        cota.definirEntradaEstimada(
                estimarTokens(prompt)
        );

        streamingLlm.iniciar(
                sessao,
                cota,
                prompt,
                chaveCache,
                null,
                mensagem
        );
    }

    private static List<TrechoNormativo> extrairFontesLegislativas(
            ResultadoBot resultado
    ) {

        if (resultado == null
                || resultado.fontes() == null
                || resultado.fontes().isEmpty()) {
            return List.of();
        }

        return resultado.fontes().stream()
                .filter(Objects::nonNull)
                .filter(fonte ->
                        fonte.texto() != null
                                && !fonte.texto().isBlank()
                )
                .toList();
    }

    private boolean podeResponderComBot(ResultadoBot resultado) {

        return resultado != null
                && resultado.status() == ResultadoBot.Status.RESOLVIDO
                && resultado.respostaEstruturada() != null
                && Double.isFinite(resultado.confianca())
                && resultado.confianca() >= CONFIANCA_MINIMA_BOT;
    }

    // =========================================================
    // QUESTÃO OAB
    // =========================================================

    private void executarQuestaoOab(
            SessaoSse sessao,
            CotaSessao cota,
            Integer questaoId,
            QuestaoContexto contexto,
            String mensagem
    ) throws Exception {

        if (contexto == null) {

            cota.estornarUmaVez();

            avisoFinal(
                    sessao,
                    "Questão não encontrada no banco."
            );

            return;
        }

        /*
         * 1. Alternativas e comentários oficiais.
         */
        List<AlternativaTutorDTO> alternativas =
                aplicarModeracao(
                        questaoRepository.alternativasDaQuestao(questaoId)
                );

        if (sessao.isEncerrada()) {
            cota.estornarUmaVez();
            return;
        }

        /*
         * 2. Apresenta primeiro os dados oficiais da questão.
         */
        sessao.enviarEvento(
                "resposta",
                formatter.montarRespostaBanco(
                        contexto,
                        alternativas
                )
        );

        /*
         * 3. Cache exato e semântico da questão.
         */
        String chaveCache = formatter.gerarChaveCache(
                contexto,
                alternativas,
                mensagem
        );

        var respostaCache = cache.buscar(
                chaveCache,
                mensagem,
                questaoId
        );

        if (respostaCache.isPresent()) {

            log.debug(
                    "Cache encontrado para questão {}.",
                    questaoId
            );

            cota.estornarUmaVez();

            sessao.comEmitter(em ->
                    sseEventWriter.enviarMeta(em, List.of())
            );

            sessao.enviarEvento(
                    "delta",
                    respostaCache.get()
            );

            sessao.concluirComSucesso();

            return;
        }

        if (sessao.isEncerrada()) {
            cota.estornarUmaVez();
            return;
        }

        /*
         * 4. RAG de comentários da própria questão e questões semelhantes.
         */
        List<FonteRag> fontes = buscarFontesSeguro(
                questaoId,
                mensagem
        );

        if (sessao.isEncerrada()) {
            cota.estornarUmaVez();
            return;
        }

        sessao.comEmitter(em ->
                sseEventWriter.enviarMeta(em, fontes)
        );

        /*
         * 5. Prompt com contexto oficial, comentários e fontes RAG.
         */
        String prompt = formatter.montarPromptLlm(
                contexto,
                alternativas,
                fontes,
                mensagem
        );

        cota.definirEntradaEstimada(
                estimarTokens(prompt)
        );

        /*
         * 6. Streaming.
         */
        streamingLlm.iniciar(
                sessao,
                cota,
                prompt,
                chaveCache,
                questaoId,
                mensagem
        );
    }

    // =========================================================
    // MODERAÇÃO
    // =========================================================

    private List<AlternativaTutorDTO> aplicarModeracao(
            List<AlternativaTutorDTO> alternativas
    ) {

        if (alternativas == null || alternativas.isEmpty()) {
            return List.of();
        }

        return alternativas.stream()
                .filter(Objects::nonNull)
                .map(alternativa -> {

                    boolean bloqueado =
                            alternativa.possuiComentario()
                                    && ragProps.isStatusBloqueado(
                                    alternativa.comentarioStatus()
                            );

                    return bloqueado
                            ? alternativa.semComentario()
                            : alternativa;
                })
                .toList();
    }

    // =========================================================
    // RAG DE QUESTÕES
    // =========================================================

    private List<FonteRag> buscarFontesSeguro(
            Integer questaoId,
            String mensagem
    ) {

        try {

            List<FonteRag> fontes = ragResolver.buscar(
                    mensagem,
                    questaoId
            );

            return fontes == null
                    ? List.of()
                    : fontes.stream()
                    .filter(Objects::nonNull)
                    .toList();

        } catch (Exception e) {

            log.warn(
                    "RAG indisponível para questão {}: {}",
                    questaoId,
                    e.getMessage()
            );

            return List.of();
        }
    }

    // =========================================================
    // ESTIMATIVA DE TOKENS
    // =========================================================

    private static int estimarTokens(String texto) {

        if (texto == null || texto.isEmpty()) {
            return 0;
        }

        return Math.max(
                1,
                (int) ((texto.length() + CARACTERES_POR_TOKEN - 1L)
                        / CARACTERES_POR_TOKEN)
        );
    }

    // =========================================================
    // AVISOS SSE
    // =========================================================

    private void avisoFinal(
            SessaoSse sessao,
            String mensagem
    ) {

        if (sessao.isEncerrada()) {
            return;
        }

        sessao.enviarEventoSilencioso(
                "resposta",
                "⚠️ " + mensagem
        );

        sessao.concluirComSucesso();
    }

    // =========================================================
    // CONSULTA DE USO
    // =========================================================

    @Override
    public UsoTutorResumo consultarUso(Long usuarioId) {

        if (usuarioId == null || usuarioId <= 0) {
            throw new IllegalArgumentException("Usuário inválido.");
        }

        LocalDate hoje = LocalDate.now(clock);

        var limites = limitesPolicy.para(usuarioId);

        var uso = cotaService.uso(
                usuarioId,
                hoje
        );

        return new UsoTutorResumo(
                uso.mensagens(),
                uso.tokens(),
                limites.mensagens(),
                limites.tokens(),
                Math.max(
                        0,
                        limites.mensagens() - uso.mensagens()
                )
        );
    }

    // =========================================================
    // FORMATAÇÃO DA RESPOSTA DETERMINÍSTICA
    // =========================================================

    private String formatarRespostaBotMarkdown(
            RespostaBotDto dto
    ) {

        if (dto == null) {
            return "⚖️ Resposta jurídica não disponível.";
        }

        StringBuilder sb = new StringBuilder();

        String nomeNorma = textoSeguro(dto.nomeNorma());
        String referencia = textoSeguro(dto.referencia());
        String status = textoSeguro(dto.statusVigencia());

        sb.append("### 📜 ")
                .append(nomeNorma.isBlank() ? "LEGISLAÇÃO" : nomeNorma)
                .append("\n\n");

        if (!referencia.isBlank()) {
            sb.append("**")
                    .append(referencia)
                    .append("**\n\n");
        }

        String caminho = textoSeguro(dto.caminhoHierarquico());

        if (!caminho.isBlank() && !caminho.equals(referencia)) {
            sb.append("*")
                    .append(caminho)
                    .append("*\n\n");
        }

        sb.append("---\n\n");

        String caput = textoSeguro(dto.textoCaput());

        if (!caput.isBlank()) {
            sb.append(caput).append("\n\n");
        }

        List<RespostaBotDto.DispositivoDto> dispositivos =
                dto.dispositivos() == null
                        ? List.of()
                        : dto.dispositivos();

        for (RespostaBotDto.DispositivoDto dispositivo : dispositivos) {

            if (dispositivo == null) {
                continue;
            }

            String identificador = textoSeguro(dispositivo.identificador());
            String texto = textoSeguro(dispositivo.texto());

            if ("PARAGRAFO".equals(dispositivo.tipo())) {

                sb.append("> **")
                        .append(identificador)
                        .append("** ")
                        .append(texto)
                        .append("\n\n");

            } else if ("INCISO".equals(dispositivo.tipo())) {

                sb.append("- **")
                        .append(identificador)
                        .append("** ")
                        .append(texto)
                        .append("\n");

            } else if ("ALINEA".equals(dispositivo.tipo())) {

                sb.append("    - **")
                        .append(identificador)
                        .append("** ")
                        .append(texto)
                        .append("\n");
            }
        }

        sb.append("\n---\n\n");

        if ("VIGENTE".equals(status)) {

            sb.append("✅ **Status:** VIGENTE\n");

        } else if ("NAO_VERIFICADO".equals(status)) {

            sb.append(
                    "⚠️ **Aviso:** A vigência não foi verificada "
                            + "na fonte original.\n"
            );

        } else {

            sb.append("⚠️ **Status:** ")
                    .append(status.isBlank() ? "NÃO INFORMADO" : status)
                    .append("\n");
        }

        String fonteSegura = validarFonteHttps(dto.fonteUrl());

        if (fonteSegura != null) {

            sb.append("\n🔗 [Consultar Fonte Oficial](")
                    .append(fonteSegura)
                    .append(")\n");
        }

        return sb.toString().trim();
    }

    private static String textoSeguro(String texto) {
        return texto == null ? "" : texto.trim();
    }

    private static String validarFonteHttps(String fonteUrl) {

        if (fonteUrl == null || fonteUrl.isBlank()) {
            return null;
        }

        try {
            URI uri = URI.create(fonteUrl.trim());

            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null) {
                return null;
            }

            return uri.toASCIIString();

        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
