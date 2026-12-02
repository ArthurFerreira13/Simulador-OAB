package com.exame.ordem.tutor.service;

import com.exame.ordem.questoes.ia.RagProperties;
import com.exame.ordem.questoes.ia.RagProviderResolver;
import com.exame.ordem.tutor.TutorIaService;
import com.exame.ordem.tutor.TutorQuestaoNaoEncontradaException;
import com.exame.ordem.tutor.TutorAcessoNegadoException;
import com.exame.ordem.tutor.config.TutorProperties;
import com.exame.ordem.tutor.dto.UsoTutorResumo;
import com.exame.ordem.questoes.ia.AlternativaTutorDTO;
import com.exame.ordem.questoes.ia.FonteRag;
import com.exame.ordem.questoes.ia.TutorQuestaoRepository;
import com.exame.ordem.tutor.dto.RespostaBotDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

@Service
public class TutorIaServiceImpl implements TutorIaService {

    private static final Logger log = LoggerFactory.getLogger(TutorIaServiceImpl.class);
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
        this.ragResolver = ragResolver;
        this.cotaService = cotaService;
        this.cotaSeguro = cotaSeguro;
        this.limitesPolicy = limitesPolicy;
        this.sseEventWriter = sseEventWriter;
        this.questaoRepository = questaoRepository;
        this.formatter = formatter;
        this.cache = cache;
        this.streamingLlm = streamingLlm;
        this.provedoresLlm = provedoresLlm;
        this.admissao = admissao;
        this.ragProps = ragProps;
        this.sseTimeoutMillis = props.sse().timeout().toMillis();
        this.clock = clock;
        this.bot = bot;
    }

    @Override
    public SseEmitter conversar(Long usuarioId, Integer questaoId, String mensagem) {
        LocalDate hoje = LocalDate.now(clock);

        var limites = limitesPolicy.para(usuarioId);
        if (limites.mensagens() <= 0 || limites.tokens() <= 0) {
            throw new TutorAcessoNegadoException("O tutor não está disponível no seu plano.");
        }

        if (questaoId != null && questaoRepository.contextoDaQuestao(questaoId).isEmpty()) {
            throw new TutorQuestaoNaoEncontradaException("Questão não encontrada.");
        }

        var permissao = admissao.adquirir(usuarioId);

        try {
            cotaService.reservar(usuarioId, hoje, limites.mensagens(), limites.tokens());
        } catch (RuntimeException e) {
            permissao.liberar();
            throw e;
        }

        var emitter = new SseEmitter(sseTimeoutMillis);
        var sessao = new SessaoSse(emitter);
        var cota = new CotaSessao(usuarioId, hoje, cotaSeguro, provedoresLlm.maxTokensResposta());

        emitter.onCompletion(() -> {
            sessao.marcarEncerrada();
            permissao.liberar();
        });
        emitter.onError(ex -> {
            sessao.marcarEncerrada();
            cota.encerrarComEstornoSeNecessario();
            permissao.liberar();
        });
        emitter.onTimeout(() -> {
            sessao.marcarEncerrada();
            cota.encerrarComEstornoSeNecessario();
            sessao.completarPorTimeout();
            permissao.liberar();
        });

        Thread.ofVirtual()
                .name("tutor-sse-" + usuarioId + "-q" + questaoId)
                .start(() -> executarFluxoTutor(sessao, cota, questaoId, mensagem));

        return emitter;
    }

    private void executarFluxoTutor(SessaoSse sessao, CotaSessao cota,
                                    Integer questaoId, String mensagem) {
        try {
            // --- INÍCIO DA LÓGICA DO BOT ---
            ResultadoBot resultadoBot = bot.tentarResolver(mensagem);

            if (resultadoBot.status() == ResultadoBot.Status.RESOLVIDO) {
                log.info("BOT resolveu a pergunta (confiança: {}). Economizando chamada de LLM.", resultadoBot.confianca());
                cota.estornarUmaVez();

                String respostaFormatada = formatarRespostaBotMarkdown(resultadoBot.respostaEstruturada());

                sessao.comEmitter(em -> sseEventWriter.enviarMeta(em, List.of()));
                sessao.enviarEvento("resposta", respostaFormatada);
                sessao.concluirComSucesso();
                return;
            }
            // --- FIM DA LÓGICA DO BOT ---

            // CHAT LIVRE: sem questão, chama o LLM diretamente (sem RAG de questões)
            if (questaoId == null) {
                log.debug("Chat livre: chamando LLM para responder à pergunta.");

                // Não chamamos o RAG de questões (que exige questaoId).
                // Apenas chamamos o LLM com um prompt genérico.
                String prompt = formatter.montarPromptLlmLivre(List.of(), mensagem);
                String chave = formatter.gerarChaveCacheLivre(mensagem);

                cota.definirEntradaEstimada(prompt.length() / CARACTERES_POR_TOKEN);
                streamingLlm.iniciar(sessao, cota, prompt, chave, null, mensagem);
                return;
            }

            // Se o BOT não resolveu e TEM questão, segue o fluxo normal (baseado em questão)
            var ctxOpt = questaoRepository.contextoDaQuestao(questaoId);
            if (ctxOpt.isEmpty()) {
                cota.estornarUmaVez();
                avisoFinal(sessao, "Questão não encontrada no banco.");
                return;
            }
            var ctx = ctxOpt.get();
            var alternativas = aplicarModeracao(questaoRepository.alternativasDaQuestao(questaoId));

            if (sessao.isEncerrada()) {
                cota.estornarUmaVez();
                return;
            }
            sessao.enviarEvento("resposta", formatter.montarRespostaBanco(ctx, alternativas));

            String chave = formatter.gerarChaveCache(ctx, alternativas, mensagem);
            var emCache = cache.buscar(chave, mensagem, questaoId);
            if (emCache.isPresent()) {
                cota.estornarUmaVez();
                sessao.comEmitter(em -> sseEventWriter.enviarMeta(em, List.of()));
                sessao.enviarEvento("delta", emCache.get());
                sessao.concluirComSucesso();
                return;
            }

            var fontes = buscarFontesSeguro(cota.usuarioId(), questaoId, mensagem);
            if (sessao.isEncerrada()) {
                cota.estornarUmaVez();
                return;
            }
            sessao.comEmitter(em -> sseEventWriter.enviarMeta(em, fontes));

            String prompt = formatter.montarPromptLlm(ctx, alternativas, fontes, mensagem);
            cota.definirEntradaEstimada(prompt.length() / CARACTERES_POR_TOKEN);
            streamingLlm.iniciar(sessao, cota, prompt, chave, questaoId, mensagem);

        } catch (Exception e) {
            log.error("Erro inesperado no fluxo do tutor (usuario={}, questao={})",
                    cota.usuarioId(), questaoId, e);
            cota.estornarUmaVez();
            avisoFinal(sessao, "Ocorreu um erro ao carregar os dados da questão.");
        }
    }

    private List<AlternativaTutorDTO> aplicarModeracao(List<AlternativaTutorDTO> alternativas) {
        return alternativas.stream()
                .map(a -> a.possuiComentario() && ragProps.isStatusBloqueado(a.comentarioStatus())
                        ? a.semComentario()
                        : a)
                .toList();
    }

    private List<FonteRag> buscarFontesSeguro(Long usuarioId, Integer questaoId, String mensagem) {
        try {
            return ragResolver.buscar(mensagem, questaoId);
        } catch (Exception e) {
            log.warn("RAG indisponível (usuario={}, questao={}): {}", usuarioId, questaoId, e.getMessage());
            return List.of();
        }
    }

    private void avisoFinal(SessaoSse sessao, String msg) {
        sessao.enviarEventoSilencioso("resposta", "⚠️ " + msg);
        sessao.concluirComSucesso();
    }

    @Override
    public UsoTutorResumo consultarUso(Long usuarioId) {
        LocalDate hoje = LocalDate.now(clock);
        var limites = limitesPolicy.para(usuarioId);
        var uso = cotaService.uso(usuarioId, hoje);

        return new UsoTutorResumo(
                uso.mensagens(),
                uso.tokens(),
                limites.mensagens(),
                limites.tokens(),
                Math.max(0, limites.mensagens() - uso.mensagens())
        );
    }

    private String formatarRespostaBotMarkdown(RespostaBotDto dto) {
        if (dto == null) return "⚖️ Resposta não disponível.";

        StringBuilder sb = new StringBuilder();
        sb.append("### 📜 ").append(dto.nomeNorma()).append("\n");
        sb.append("**").append(dto.referencia()).append("**\n\n");

        if (dto.caminhoHierarquico() != null && !dto.caminhoHierarquico().equals(dto.referencia())) {
            sb.append("*").append(dto.caminhoHierarquico()).append("*\n\n");
        }

        sb.append("---\n\n");

        if (dto.textoCaput() != null && !dto.textoCaput().isBlank()) {
            sb.append(dto.textoCaput()).append("\n\n");
        }

        for (RespostaBotDto.DispositivoDto d : dto.dispositivos()) {
            if ("PARAGRAFO".equals(d.tipo())) {
                sb.append("\n> **").append(d.identificador()).append("** ").append(d.texto()).append("\n\n");
            } else if ("INCISO".equals(d.tipo())) {
                sb.append("- **").append(d.identificador()).append("** ").append(d.texto()).append("\n");
            } else if ("ALINEA".equals(d.tipo())) {
                sb.append("    - **").append(d.identificador()).append("** ").append(d.texto()).append("\n");
            }
        }

        sb.append("\n---\n\n");

        if ("VIGENTE".equals(dto.statusVigencia())) {
            sb.append("✅ **Status:** VIGENTE\n");
        } else if ("NAO_VERIFICADO".equals(dto.statusVigencia())) {
            sb.append("⚠️ **Aviso:** Vigência não verificada na fonte original.\n");
        } else {
            sb.append("⚠️ **Status:** ").append(dto.statusVigencia()).append("\n");
        }

        if (dto.fonteUrl() != null && !dto.fonteUrl().isBlank()) {
            sb.append("\n🔗 [Fonte Oficial](").append(dto.fonteUrl()).append(")\n");
        }

        return sb.toString();
    }
}