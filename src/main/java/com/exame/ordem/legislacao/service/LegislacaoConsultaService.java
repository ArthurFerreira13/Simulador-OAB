package com.exame.ordem.legislacao.service;

import com.exame.ordem.legislacao.LegislacaoConsulta;
import com.exame.ordem.legislacao.dto.ContextoConsultaLegislacao;
import com.exame.ordem.legislacao.dto.MotivoFalha;
import com.exame.ordem.legislacao.dto.ResultadoLegislacao;
import com.exame.ordem.legislacao.dto.SituacaoVigencia;
import com.exame.ordem.legislacao.dto.TrechoNormativo;
import com.exame.ordem.legislacao.internal.LegislacaoRepository;
import com.exame.ordem.legislacao.internal.TextoBusca;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Consulta somente local sobre o que foi PUBLICADO: resolução exata de referência
 * ("art. 5º da CF") com expansão pai-filho, e busca textual como complemento. A Fase B acrescenta
 * a busca vetorial e a fusão por RRF, sem mudar este contrato.
 *
 * <p>Regras desta classe:
 * <ul>
 *   <li>vários apelidos de norma na mesma pergunta ("art. 37 da CF e art. 97 do CTN"): cada artigo
 *       é procurado na norma a que pertence, e não na primeira norma encontrada;</li>
 *   <li>apelido longo vence o curto que está dentro dele (LINDB × Código Civil);</li>
 *   <li>REVOGADO e VETADO são fonte de pesquisa, mas nunca fundamento vigente: a base só é
 *       suficiente se houver ao menos um trecho VIGENTE, e os não vigentes seguem avisados;</li>
 *   <li>artigo citado sem texto na base (norma não ingerida ou artigo inexistente) é sempre
 *       declarado no aviso, para o chamador não deixar o modelo descrevê-lo de memória.</li>
 * </ul>
 */
@Service
class LegislacaoConsultaService implements LegislacaoConsulta {

    private static final int MAX_ARTIGOS_POR_PERGUNTA = 3;
    /** Cabe o maior artigo com todos os filhos (CF art. 5º tem mais de 100 dispositivos). */
    private static final int MAX_TRECHOS_POR_ARTIGO = 200;
    /** Teto da parte de busca textual, independente do limite pedido: pergunta aberta não traz centenas de trechos. */
    private static final int MAX_TRECHOS_TEXTUAIS = 20;
    private static final int MAX_NAO_VIGENTES_NO_AVISO = 5;
    private static final char MASCARA = '#';

    /** Lê o texto sem acento e com pontuação: "art. 121-A", "artigo 5", "arts. 5". Sufixo só com hífen. */
    private static final Pattern ARTIGO_REF = Pattern.compile(
            "\\bart(?:igos?|s)?\\.?\\s*(\\d+(?:\\.\\d{3})*)(?:\\s*-\\s*([a-z])\\b)?");

    private final LegislacaoRepository repo;
    private final Clock clock;
    private final double minimoRank;
    private final double minimoRankSuficiente;
    private final LoadingCache<String, List<Apelido>> apelidos;

    LegislacaoConsultaService(LegislacaoRepository repo, Clock clock,
                              @Value("${app.legislacao.consulta.min-rank:0.15}") double minimoRank,
                              @Value("${app.legislacao.consulta.min-rank-suficiente:0.30}") double minimoRankSuficiente) {
        this.repo = repo;
        this.clock = clock;
        this.minimoRank = minimoRank;
        this.minimoRankSuficiente = minimoRankSuficiente;
        // Poucas dezenas de apelidos: recarregados a cada 5 min (uma ingestão nova vale em até 5 min).
        // Ordem: do maior para o menor, para o apelido longo mascarar o curto que está dentro dele.
        this.apelidos = Caffeine.newBuilder()
                .maximumSize(1)
                .expireAfterWrite(Duration.ofMinutes(5))
                .build(k -> repo.todosAliases().stream()
                        .map(a -> new Apelido(a, TextoBusca.normalizarParaAlias(a)))
                        .filter(a -> !a.chave().isBlank())
                        .sorted(Comparator.comparingInt((Apelido a) -> a.chave().length()).reversed())
                        .toList());
    }

    @Override
    public ResultadoLegislacao buscar(ContextoConsultaLegislacao c) {
        if (c.dataReferencia() != null && c.dataReferencia().isBefore(LocalDate.now(clock))) {
            return ResultadoLegislacao.semBase(MotivoFalha.HISTORICO_NAO_SUPORTADO,
                    "Consulta por data passada ainda não é suportada: as versões "
                            + "históricas não têm vigência verificada.");
        }

        List<NormaCitada> normas = acharNormas(c.pergunta());
        List<ArtigoRef> artigos = artigosCitados(c.pergunta());
        List<ParArtigoNorma> pares = associar(artigos, normas);

        Map<UUID, TrechoNormativo> escolhidos = new LinkedHashMap<>();
        Set<String> artigosSemTexto = new LinkedHashSet<>();
        boolean truncou = false;

        for (ParArtigoNorma par : pares) {
            // Pede um a mais que o teto: só assim dá para saber que o artigo tem mais dispositivos do que cabe.
            List<TrechoNormativo> achados = repo.artigoComFilhos(par.normaId(), par.chave(), MAX_TRECHOS_POR_ARTIGO + 1);
            if (achados.size() > MAX_TRECHOS_POR_ARTIGO) {
                truncou = true;
                achados = achados.subList(0, MAX_TRECHOS_POR_ARTIGO);
            }
            if (achados.isEmpty()) {
                artigosSemTexto.add(rotuloArtigo(par.chave()));
                continue;
            }
            for (TrechoNormativo t : achados) {
                if (escolhidos.size() >= c.limite()) {
                    truncou = true;
                    break;
                }
                escolhidos.putIfAbsent(t.versaoDispositivoId(), t);
            }
        }
        boolean temExato = !escolhidos.isEmpty();

        // Artigos citados que nem foram ligados a uma norma (nenhum apelido de norma na pergunta).
        Set<String> chavesLigadas = new HashSet<>();
        pares.forEach(p -> chavesLigadas.add(p.chave()));
        List<String> artigosSemNorma = artigos.stream()
                .map(ArtigoRef::chave)
                .filter(k -> !chavesLigadas.contains(k))
                .map(LegislacaoConsultaService::rotuloArtigo)
                .toList();
        String avisoArtigos = avisoArtigos(artigosSemTexto, artigosSemNorma);

        // O aluno citou um dispositivo e ele não está vigente: informar, sem completar com busca textual.
        if (temExato && escolhidos.values().stream().noneMatch(LegislacaoConsultaService::vigente)) {
            List<TrechoNormativo> contexto = new ArrayList<>(escolhidos.values());
            return ResultadoLegislacao.semBaseComContexto(MotivoFalha.SOMENTE_NAO_VIGENTES, contexto,
                    juntar(aviso(contexto, true, truncou, true), avisoArtigos));
        }

        int restantes = Math.min(c.limite() - escolhidos.size(), MAX_TRECHOS_TEXTUAIS);
        if (restantes > 0) {
            // Com uma única norma na pergunta a busca textual fica dentro dela; com várias (ou nenhuma), em todas.
            UUID normaDaBusca = normas.size() == 1 ? normas.get(0).id() : null;
            for (TrechoNormativo t : repo.buscaTextual(c.pergunta(), normaDaBusca, restantes, minimoRank)) {
                escolhidos.putIfAbsent(t.versaoDispositivoId(), t);
            }
        }

        List<TrechoNormativo> trechos = new ArrayList<>(escolhidos.values());
        if (trechos.isEmpty()) {
            return ResultadoLegislacao.semBase(MotivoFalha.SEM_TRECHOS,
                    juntar("Nenhum trecho publicado com evidência suficiente para esta pergunta.", avisoArtigos));
        }
        if (temExato) {
            return ResultadoLegislacao.comBase(trechos,
                    juntar(aviso(trechos, true, truncou, false), avisoArtigos));
        }

        // Sem referência exata: só a busca textual. Precisa de trecho vigente e de relevância razoável.
        double melhorRelevancia = trechos.stream().filter(LegislacaoConsultaService::vigente)
                .mapToDouble(TrechoNormativo::relevancia).max().orElse(-1);
        if (melhorRelevancia < 0) {
            return ResultadoLegislacao.semBaseComContexto(MotivoFalha.SOMENTE_NAO_VIGENTES, trechos,
                    juntar(aviso(trechos, false, truncou, true), avisoArtigos));
        }
        if (melhorRelevancia < minimoRankSuficiente) {
            return ResultadoLegislacao.semBaseComContexto(MotivoFalha.EVIDENCIA_FRACA, trechos,
                    juntar("Só há trechos de busca textual com relevância baixa: não os cite como fundamento. "
                            + aviso(trechos, false, truncou, false), avisoArtigos));
        }
        return ResultadoLegislacao.comBase(trechos,
                juntar(aviso(trechos, false, truncou, false), avisoArtigos));
    }

    @Override
    public Optional<TrechoNormativo> trecho(UUID versaoDispositivoId) {
        return repo.trechoPorVersao(versaoDispositivoId);
    }

    // ------------------------------------------------------------------ normas

    /**
     * Normas citadas na pergunta, em ordem de aparição. O texto é comparado pela forma de apelido
     * ({@link TextoBusca#normalizarParaAlias}); cada apelido encontrado é mascarado, para que um
     * apelido curto não case dentro de um longo ("codigo civil" dentro de
     * "lei de introducao ao codigo civil").
     */
    private List<NormaCitada> acharNormas(String pergunta) {
        String texto = TextoBusca.normalizarParaAlias(pergunta);
        StringBuilder mascarado = new StringBuilder(" ").append(texto).append(' ');
        List<NormaCitada> achadas = new ArrayList<>();
        Set<UUID> vistas = new HashSet<>();

        for (Apelido apelido : apelidos.get("todos")) {
            String alvo = " " + apelido.chave() + " ";
            int de = 0;
            int idx;
            while ((idx = mascarado.indexOf(alvo, de)) >= 0) {
                int inicio = idx + 1; // posição do apelido em "mascarado" (que tem 1 espaço à frente)
                int posicao = tokensAntes(texto, inicio - 1);
                for (int i = inicio; i < inicio + apelido.chave().length(); i++) {
                    mascarado.setCharAt(i, MASCARA);
                }
                repo.normaPorAlias(apelido.original())
                        .filter(vistas::add)
                        .ifPresent(id -> achadas.add(new NormaCitada(id, posicao)));
                de = inicio + apelido.chave().length();
            }
        }
        achadas.sort(Comparator.comparingInt(NormaCitada::posicao));
        return achadas;
    }

    // ------------------------------------------------------------------ artigos

    /** Artigos citados ("art-5", "art-121-A") com a posição em tokens, sem repetição, até o máximo. */
    static List<ArtigoRef> artigosCitados(String pergunta) {
        String texto = TextoBusca.minusculoSemAcento(pergunta);
        List<ArtigoRef> refs = new ArrayList<>();
        Set<String> vistas = new LinkedHashSet<>();
        Matcher m = ARTIGO_REF.matcher(texto);
        while (m.find() && refs.size() < MAX_ARTIGOS_POR_PERGUNTA) {
            String letra = m.group(2) == null ? "" : "-" + m.group(2).toUpperCase();
            String chave = "art-" + m.group(1).replace(".", "") + letra;
            if (vistas.add(chave)) {
                String antes = TextoBusca.normalizar(texto.substring(0, m.start()));
                refs.add(new ArtigoRef(chave, antes.isEmpty() ? 0 : tokensAntes(antes, antes.length()) + 1));
            }
        }
        return refs;
    }

    /**
     * Liga cada artigo à sua norma. O texto é dividido em trechos que começam em cada artigo:
     * 1) a norma que aparece dentro do trecho do artigo ("art. 97 do CTN");
     * 2) senão, a última norma antes do artigo ("no CP, art. 121 e art. 122");
     * 3) senão, a primeira norma depois ("art. 5 e art. 6 da CF").
     * Sem nenhuma norma na pergunta não há ligação: a pergunta cai na busca textual.
     */
    static List<ParArtigoNorma> associar(List<ArtigoRef> artigos, List<NormaCitada> normas) {
        if (normas.isEmpty()) {
            return List.of();
        }
        Set<ParArtigoNorma> pares = new LinkedHashSet<>();
        for (int i = 0; i < artigos.size(); i++) {
            ArtigoRef artigo = artigos.get(i);
            int fimDoTrecho = i + 1 < artigos.size() ? artigos.get(i + 1).posicao() : Integer.MAX_VALUE;

            Optional<NormaCitada> dentro = normas.stream()
                    .filter(n -> n.posicao() > artigo.posicao() && n.posicao() < fimDoTrecho)
                    .findFirst();
            Optional<NormaCitada> escolhida = dentro
                    .or(() -> normas.stream().filter(n -> n.posicao() < artigo.posicao()).reduce((a, b) -> b))
                    .or(() -> normas.stream().filter(n -> n.posicao() > artigo.posicao()).findFirst());
            escolhida.ifPresent(n -> pares.add(new ParArtigoNorma(artigo.chave(), n.id())));
        }
        return List.copyOf(pares);
    }

    // ------------------------------------------------------------------ interno

    /** Quantos tokens (separados por espaço) existem antes do índice, em texto já normalizado. */
    private static int tokensAntes(String textoNormalizado, int indice) {
        int espacos = 0;
        for (int i = 0; i < indice && i < textoNormalizado.length(); i++) {
            if (textoNormalizado.charAt(i) == ' ') {
                espacos++;
            }
        }
        return espacos;
    }

    private static boolean vigente(TrechoNormativo t) {
        return t.situacao() == SituacaoVigencia.VIGENTE;
    }

    /** "art-121-A" -> "Art. 121-A". */
    private static String rotuloArtigo(String chave) {
        return chave.startsWith("art-") ? "Art. " + chave.substring(4) : chave;
    }

    /** Aviso sobre artigos citados sem texto na base ou sem norma identificada; null se não houver. */
    private static String avisoArtigos(Set<String> semTexto, List<String> semNorma) {
        List<String> avisos = new ArrayList<>();
        if (!semTexto.isEmpty()) {
            avisos.add("Artigo(s) citado(s) " + ResultadoLegislacao.AVISO_ARTIGO_SEM_TEXTO + ": "
                    + String.join("; ", semTexto) + ". Não descreva nem compare o conteúdo desses dispositivos; "
                    + "informe que o texto não foi localizado e que o aluno deve conferi-lo na legislação.");
        }
        if (!semNorma.isEmpty()) {
            avisos.add("Artigo(s) citado(s) sem norma identificada na pergunta: "
                    + String.join("; ", semNorma) + ". Não atribua o número a nenhuma norma específica.");
        }
        return avisos.isEmpty() ? null : String.join(" ", avisos);
    }

    private static String juntar(String base, String extra) {
        if (extra == null || extra.isBlank()) return base;
        if (base == null || base.isBlank()) return extra;
        return base + " " + extra;
    }

    private static String aviso(List<TrechoNormativo> trechos, boolean temExato, boolean truncou,
                                boolean semVigentes) {
        List<String> avisos = new ArrayList<>();
        if (semVigentes) {
            avisos.add(temExato
                    ? "O dispositivo citado não consta como vigente."
                    : "Nenhum trecho vigente foi encontrado; os recuperados servem só de contexto.");
        }
        List<String> naoVigentes = trechos.stream()
                .filter(t -> t.situacao().verificada() && !vigente(t))
                .map(t -> t.referencia() + " (" + t.situacao() + ")")
                .distinct()
                .toList();
        if (!naoVigentes.isEmpty()) {
            String lista = String.join("; ", naoVigentes.stream().limit(MAX_NAO_VIGENTES_NO_AVISO).toList());
            String resto = naoVigentes.size() > MAX_NAO_VIGENTES_NO_AVISO
                    ? " e mais " + (naoVigentes.size() - MAX_NAO_VIGENTES_NO_AVISO) : "";
            avisos.add("Dispositivos não vigentes (não os apresente como direito vigente): " + lista + resto + ".");
        }
        if (trechos.stream().anyMatch(t -> !t.situacao().verificada())) {
            avisos.add("Há trechos com vigência não verificada pela fonte: não apresente como vigentes.");
        }
        if (!temExato) {
            avisos.add("Trechos recuperados por busca textual; confirme se respondem à pergunta antes de citar.");
        }
        if (truncou) {
            avisos.add(ResultadoLegislacao.AVISO_RESULTADO_LIMITADO
                    + " ao máximo de trechos pedido: o artigo tem mais dispositivos do que os listados.");
        }
        return avisos.isEmpty() ? null : String.join(" ", avisos);
    }

    private record Apelido(String original, String chave) {}

    record ArtigoRef(String chave, int posicao) {}

    record NormaCitada(UUID id, int posicao) {}

    record ParArtigoNorma(String chave, UUID normaId) {}
}