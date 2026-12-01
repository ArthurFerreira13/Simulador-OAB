package com.exame.ordem.legislacao.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extrai a hierarquia de dispositivos de um texto legal normalizado (linhas separadas por {@code \n}).
 *
 * <p>Reconhece a estrutura formal (PARTE, LIVRO, TÍTULO, CAPÍTULO, SEÇÃO, SUBSECÇÃO), os artigos
 * ({@code Art. Nº}) e suas subdivisões (parágrafo, inciso, alínea), na ordem em que aparecem.
 *
 * <p>Cada dispositivo recebe uma {@code chaveLogica} estável — a identidade do dispositivo na
 * hierarquia — que serve de base para versionamento no banco. Texto entre aspas (leis citadas
 * dentro da norma) e quadros de histórico de alterações do Senado não são dispositivos.
 */
public final class EstruturaLegalParser {

    /**
     * Versão do parser. Fica registrada no documento e no job (pipeline) para rastreio. Mudá-la NÃO
     * reprocessa sozinha: o checksum é do texto da fonte. Para reaplicar um parser novo sobre o mesmo
     * texto, a ingestão precisa de forcarReprocessamento=true.
     */
    public static final String VERSAO = "estrutura-texto-8";

    public enum Tipo { PARTE, LIVRO, TITULO, CAPITULO, SECAO, SUBSECAO, ARTIGO, PARAGRAFO, INCISO, ALINEA }

    public enum Situacao { UNKNOWN, REVOGADO, VETADO }

    public enum TipoAlteracao { NENHUMA, REDACAO_DADA, INCLUIDO, RENUMERADO, REVOGADO, VETADO }

    public record Dispositivo(
            Tipo tipo,
            String identificador,
            String chaveLogica,
            String chaveLogicaPai,
            String caminho,
            int ordem,
            String texto,
            Situacao situacao,
            TipoAlteracao tipoAlteracao,
            String normaAlteradora
    ) {}

    public record Resultado(List<Dispositivo> dispositivos, List<String> avisos) {
        public long quantidade(Tipo tipo) {
            return dispositivos.stream().filter(d -> d.tipo() == tipo).count();
        }
    }

    private static final String ORDINAL = "(?:\\u00BA|\\u00B0|o(?!\\p{L}))?";

    private static final Pattern ESTRUTURA = Pattern.compile(
            "^(PARTE|LIVRO|T[\\u00CDI]TULO|CAP[\\u00CDI]TULO|SE[\\u00C7C][\\u00C3A]O|SUBSE[\\u00C7C][\\u00C3A]O)\\s+"
                    + "([IVXLCDM]+(?:-[A-Z])?|[\\u00DAU]NICO|GERAL|ESPECIAL)(?=$|\\s|[-\\u2013\\u2014.])(.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ARTIGO = Pattern.compile(
            "^Art\\.?\\s*(\\d+(?:\\.\\d{3})*)\\s*" + ORDINAL + "(?:-([A-Z])\\b)?");

    private static final Pattern PARAGRAFO = Pattern.compile(
            "^\\u00A7\\s*(\\d+(?:\\.\\d{3})*)\\s*" + ORDINAL + "(?:-([A-Z])\\b)?");

    private static final Pattern PARAGRAFO_UNICO = Pattern.compile(
            "^Par[\\u00E1a]grafo\\s+[\\u00FAu]nico", Pattern.CASE_INSENSITIVE);

    private static final Pattern INCISO = Pattern.compile(
            "^([IVXLCDM]+)(?:\\s*-\\s*([A-Z])\\b)?\\s*[-\\u2013\\u2014]\\s+\\S");

    private static final Pattern ALINEA = Pattern.compile("^([a-z])\\)\\s+\\S");

    private static final Pattern ANOTACAO = Pattern.compile(
            "\\((Reda[\\u00E7c][\\u00E3a]o dada|Inclu[\\u00ED i]d[oa]|Revogad[oa]|Vetad[oa]|Renumerad[oa])([^)]*)\\)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern NORMA_ALTERADORA = Pattern.compile(
            "\\bpel[oa]s?\\s+(.{3,300})$", Pattern.CASE_INSENSITIVE);

    /** Palavras-chave que identificam uma linha do quadro de histórico de alterações. */
    private static final String PALAVRAS_HISTORICO_ALT =
            "(?:Altera|Acr[e\\u00E9]scimo|Revoga|Vetad|Reda[c\\u00E7]|Inclus|Renumera)";

    /**
     * Linha do quadro de histórico de alterações da página do Senado. Não é dispositivo da norma.
     *
     * <p>Formato: "Art. 7 - Alteração", "Art. 7, caput, Inciso 21 - Acréscimo Vetado ...". A palavra-chave
     * só vale logo após o hífen que segue a referência. Procurá-la em qualquer ponto da linha descartava
     * artigos em vigor cujo texto traz "(Redação dada pela ...)", "revogada", "inclusive" etc.
     * (ex.: CP art. 14, CPP art. 319, CPC art. 14).
     */
    private static final Pattern LINHA_HISTORICO = Pattern.compile(
            "^(?:Art\\.?|\\u00A7)\\s*\\d+(?:\\.\\d{3})*(?:-[A-Z])?"
                    + "(?:,[^-]{0,80})?\\s*-\\s*"
                    + PALAVRAS_HISTORICO_ALT + ".*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static final int NIVEIS_ESTRUTURA = 6;

    /** Trava: aspas que nunca fecham não podem engolir o resto da norma. */
    private static final int MAX_LINHAS_CITACAO = 300;

    /** Abaixo disso, avisa que o parser provavelmente perdeu dispositivos. */
    private static final int MINIMO_ESPERADO_DISPOSITIVOS = 50;

    private EstruturaLegalParser() {}

    public static Resultado analisar(String textoNormalizado) {
        List<No> nos = new ArrayList<>();
        No[] estrutura = new No[NIVEIS_ESTRUTURA];
        No artigo = null, paragrafo = null, inciso = null, atual = null;
        List<String> avisosAnalise = new ArrayList<>();
        boolean emCitacao = false;
        int linhasNaCitacao = 0;
        boolean emHistorico = false;

        for (String linha : textoNormalizado.split("\n")) {
            if (linha.isBlank()) {
                continue;
            }

            // Parar a leitura ao encontrar o ANEXO (evita engolir tabelas no último artigo).
            if (linha.matches("^(ANEXO|Anexo)\\b.*") && linha.length() < 100) {
                break;
            }

            // Quadro de histórico de alterações (Senado): ignora a linha e as que a continuam.
            if (!emCitacao && LINHA_HISTORICO.matcher(linha.strip()).matches()) {
                emHistorico = true;
                continue;
            }

            // Texto entre aspas (ex.: artigos de OUTRAS leis reescritos nas disposições finais) não é
            // dispositivo desta norma: vira texto corrido do dispositivo atual.
            String t = linha.strip();
            if (!emCitacao && abreCitacao(t)) {
                emCitacao = true;
                linhasNaCitacao = 0;
            }
            if (emCitacao) {
                if (atual != null) {
                    atual.linhas.add(linha);
                }
                linhasNaCitacao++;
                if (fechaCitacao(t, linhasNaCitacao == 1) || linhasNaCitacao > MAX_LINHAS_CITACAO) {
                    emCitacao = false;
                }
                continue;
            }

            No novo = reconhecer(linha, estrutura, artigo, paragrafo, inciso);
            if (novo == null) {
                if (emHistorico) {
                    continue;
                }
                if (atual != null) {
                    atual.linhas.add(linha);
                }
                continue;
            }
            emHistorico = false;

            // Preâmbulo descartado: se achamos o primeiro artigo sob estrutura, o "Art. 1" solto anterior
            // era o decreto de aprovação, não a lei em si. Usa chave ("art-1") para cobrir com ou sem ordinal.
            if (novo.tipo == Tipo.ARTIGO && "art-1".equals(novo.chave) && novo.pai != null) {
                boolean jaTemArt1Solto = nos.stream().anyMatch(n -> n.tipo == Tipo.ARTIGO
                        && "art-1".equals(n.chave) && n.pai == null);
                if (jaTemArt1Solto) {
                    nos.clear();
                    avisosAnalise.add("Preâmbulo descartado ao encontrar o início real da lei "
                            + "(Art. 1º sob estrutura).");
                }
            }

            switch (novo.tipo) {
                case PARTE, LIVRO, TITULO, CAPITULO, SECAO, SUBSECAO -> {
                    int nivel = novo.tipo.ordinal();
                    for (int i = nivel; i < NIVEIS_ESTRUTURA; i++) estrutura[i] = null;
                    estrutura[nivel] = novo;
                    artigo = paragrafo = inciso = null;
                }
                case ARTIGO -> { artigo = novo; paragrafo = inciso = null; }
                case PARAGRAFO -> { paragrafo = novo; inciso = null; }
                case INCISO -> inciso = novo;
                case ALINEA -> { }
            }
            nos.add(novo);
            atual = novo;
        }

        Resultado r = montar(nos);
        List<String> avisosFinais = new ArrayList<>(avisosAnalise);
        avisosFinais.addAll(r.avisos());

        if (!r.dispositivos().isEmpty() && r.dispositivos().size() < MINIMO_ESPERADO_DISPOSITIVOS) {
            avisosFinais.add(0, "SUSPEITO: apenas " + r.dispositivos().size()
                    + " dispositivos reconhecidos; verifique quebra de linha e formato da fonte.");
        }
        return new Resultado(r.dispositivos(), List.copyOf(avisosFinais));
    }

    // ------------------------------------------------------------------ citações

    private static boolean abreCitacao(String t) {
        return t.startsWith("\u201C") || t.startsWith("\"");
    }

    private static boolean fechaCitacao(String t, boolean primeiraLinha) {
        if (t.indexOf('\u201D') >= 0) {
            return true;
        }
        return t.indexOf('"', primeiraLinha ? 1 : 0) >= 0;
    }

    // ------------------------------------------------------------------ reconhecimento

    private static No reconhecer(String linha, No[] estrutura, No artigo, No paragrafo, No inciso) {
        Matcher m = ESTRUTURA.matcher(linha);
        if (m.matches() && restoValido(m.group(3))) {
            return estrutural(m.group(1), m.group(2), linha, estrutura);
        }

        m = ARTIGO.matcher(linha);
        if (m.find() && !linha.substring(m.end()).stripLeading().startsWith(",")) {
            String num = m.group(1);
            boolean ordinal = linha.substring(m.start(1) + num.length()).stripLeading()
                    .matches("^(\\u00BA|\\u00B0|o(?!\\p{L})).*");
            String letra = m.group(2);
            String sufixo = (ordinal ? "\u00BA" : "") + (letra != null ? "-" + letra : "");
            String chave = "art-" + num.replace(".", "") + (letra != null ? "-" + letra : "");
            No n = new No(Tipo.ARTIGO, "Art. " + num + sufixo, chave, ultimoEstrutural(estrutura));
            n.linhas.add(linha);
            return n;
        }

        if (artigo == null) {
            return null;
        }

        m = PARAGRAFO_UNICO.matcher(linha);
        if (m.find()) {
            No n = new No(Tipo.PARAGRAFO, "Par\u00E1grafo \u00FAnico", artigo.chave + "/par-unico", artigo);
            n.linhas.add(linha);
            return n;
        }
        m = PARAGRAFO.matcher(linha);
        if (m.find()) {
            String num = m.group(1);
            boolean ordinal = linha.substring(m.start(1) + num.length()).stripLeading()
                    .matches("^(\\u00BA|\\u00B0|o(?!\\p{L})).*");
            String letra = m.group(2);
            String id = "\u00A7 " + num + (ordinal ? "\u00BA" : "") + (letra != null ? "-" + letra : "");
            String chave = artigo.chave + "/par-" + num.replace(".", "") + (letra != null ? "-" + letra : "");
            No n = new No(Tipo.PARAGRAFO, id, chave, artigo);
            n.linhas.add(linha);
            return n;
        }
        m = INCISO.matcher(linha);
        if (m.find()) {
            No pai = paragrafo != null ? paragrafo : artigo;
            String letra = m.group(2);
            String id = m.group(1) + (letra != null ? "-" + letra : "");
            No n = new No(Tipo.INCISO, id, pai.chave + "/inc-" + id, pai);
            n.linhas.add(linha);
            return n;
        }
        m = ALINEA.matcher(linha);
        if (m.find()) {
            No pai = inciso != null ? inciso : (paragrafo != null ? paragrafo : artigo);
            No n = new No(Tipo.ALINEA, m.group(1), pai.chave + "/ali-" + m.group(1), pai);
            n.linhas.add(linha);
            return n;
        }
        return null;
    }

    private static boolean restoValido(String resto) {
        String r = resto.strip();
        return r.isEmpty() || !Character.isLowerCase(r.codePointAt(0));
    }

    private static No estrutural(String palavra, String numeral, String linha, No[] estrutura) {
        String base = palavra.toUpperCase(Locale.ROOT)
                .replace("\u00CD", "I").replace("\u00C7", "C").replace("\u00C3", "A");
        Tipo tipo = switch (base) {
            case "PARTE" -> Tipo.PARTE;
            case "LIVRO" -> Tipo.LIVRO;
            case "TITULO" -> Tipo.TITULO;
            case "CAPITULO" -> Tipo.CAPITULO;
            case "SECAO" -> Tipo.SECAO;
            default -> Tipo.SUBSECAO;
        };
        String rotulo = switch (tipo) {
            case PARTE -> "Parte";
            case LIVRO -> "Livro";
            case TITULO -> "T\u00EDtulo";
            case CAPITULO -> "Cap\u00EDtulo";
            case SECAO -> "Se\u00E7\u00E3o";
            default -> "Subse\u00E7\u00E3o";
        };
        String num = numeral.toUpperCase(Locale.ROOT).equals("UNICO") || numeral.equalsIgnoreCase("\u00DAnico")
                ? "\u00DAnico" : (numeral.length() > 3 && !numeral.matches("[IVXLCDM-]+[A-Z]?")
                ? capitalizar(numeral) : numeral.toUpperCase(Locale.ROOT));
        String ancestrais = estrutura.length == 0 ? "" : chaveEstruturalAte(estrutura, tipo.ordinal());
        String chave = (ancestrais.isEmpty() ? "" : ancestrais + "/") + prefixo(tipo) + "-" + num.toLowerCase(Locale.ROOT)
                .replace("\u00FA", "u");
        No pai = ancestralEstrutural(estrutura, tipo.ordinal());
        No n = new No(tipo, rotulo + " " + num, chave, pai);
        n.linhas.add(linha);
        return n;
    }

    private static String chaveEstruturalAte(No[] estrutura, int nivel) {
        No pai = ancestralEstrutural(estrutura, nivel);
        return pai == null ? "" : pai.chave;
    }

    private static No ancestralEstrutural(No[] estrutura, int nivel) {
        for (int i = nivel - 1; i >= 0; i--) {
            if (estrutura[i] != null) return estrutura[i];
        }
        return null;
    }

    private static No ultimoEstrutural(No[] estrutura) {
        for (int i = NIVEIS_ESTRUTURA - 1; i >= 0; i--) {
            if (estrutura[i] != null) return estrutura[i];
        }
        return null;
    }

    private static String prefixo(Tipo t) {
        return switch (t) {
            case PARTE -> "parte";
            case LIVRO -> "liv";
            case TITULO -> "tit";
            case CAPITULO -> "cap";
            case SECAO -> "sec";
            default -> "sub";
        };
    }

    private static String capitalizar(String s) {
        return s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1).toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ montagem

    private static Resultado montar(List<No> nos) {
        List<String> avisos = new ArrayList<>();
        List<Dispositivo> saida = new ArrayList<>();
        Map<String, Integer> repeticoes = new HashMap<>();
        Map<No, String> chaveFinal = new HashMap<>();
        int numeroAnterior = -1;

        for (int i = 0; i < nos.size(); i++) {
            No n = nos.get(i);
            String chave = n.chave;

            if (n.pai != null && chaveFinal.containsKey(n.pai) && !chaveFinal.get(n.pai).equals(n.pai.chave)
                    && chave.startsWith(n.pai.chave + "/")) {
                chave = chaveFinal.get(n.pai) + chave.substring(n.pai.chave.length());
            }

            int vez = repeticoes.merge(chave, 1, Integer::sum);
            if (vez > 1) {
                chave = chave + "#" + vez;
                avisos.add("Dispositivo repetido: " + n.identificador + " (ocorr\u00EAncia " + vez
                        + "); verifique se n\u00E3o \u00E9 cita\u00E7\u00E3o ou quebra de linha.");
            }
            chaveFinal.put(n, chave);

            if (n.tipo == Tipo.ARTIGO) {
                int numero = Integer.parseInt(n.chave.substring(4).split("-")[0]);
                if (numero < numeroAnterior) {
                    avisos.add("Numera\u00E7\u00E3o n\u00E3o crescente em " + n.identificador
                            + "; poss\u00EDvel quebra de linha dentro de uma refer\u00EAncia.");
                }
                numeroAnterior = numero;
            }

            String texto = String.join("\n", n.linhas).strip();
            Marca marca = interpretarNotas(texto);
            String pai = n.pai == null ? null : chaveFinal.get(n.pai);
            String caminho = n.pai == null ? n.identificador : caminhoDe(n.pai) + " > " + n.identificador;
            saida.add(new Dispositivo(n.tipo, n.identificador, chave, pai, caminho, i + 1, texto,
                    marca.situacao, marca.alteracao, marca.normaAlteradora));
        }

        if (saida.stream().noneMatch(d -> d.tipo() == Tipo.ARTIGO)) {
            throw new IllegalArgumentException("Texto sem nenhum artigo reconhecido.");
        }
        return new Resultado(List.copyOf(saida), List.copyOf(avisos));
    }

    private static String caminhoDe(No n) {
        StringBuilder sb = new StringBuilder(n.identificador);
        for (No p = n.pai; p != null; p = p.pai) {
            sb.insert(0, p.identificador + " > ");
        }
        return sb.toString();
    }

    private record Marca(Situacao situacao, TipoAlteracao alteracao, String normaAlteradora) {}

    private static Marca interpretarNotas(String texto) {
        Matcher m = ANOTACAO.matcher(texto);
        TipoAlteracao alteracao = TipoAlteracao.NENHUMA;
        String norma = null;
        while (m.find()) {
            String nota = m.group(1).toLowerCase(Locale.ROOT);
            TipoAlteracao tipo = nota.startsWith("reda") ? TipoAlteracao.REDACAO_DADA
                    : nota.startsWith("inclu") ? TipoAlteracao.INCLUIDO
                    : nota.startsWith("revog") ? TipoAlteracao.REVOGADO
                    : nota.startsWith("vetad") ? TipoAlteracao.VETADO
                    : TipoAlteracao.RENUMERADO;
            alteracao = tipo;
            Matcher n = NORMA_ALTERADORA.matcher(m.group(2).strip());
            norma = n.find() ? n.group(1).strip() : null;
        }
        Situacao situacao = alteracao == TipoAlteracao.REVOGADO ? Situacao.REVOGADO
                : alteracao == TipoAlteracao.VETADO ? Situacao.VETADO
                : Situacao.UNKNOWN;
        return new Marca(situacao, alteracao, norma);
    }

    private static final class No {
        final Tipo tipo;
        final String identificador;
        final String chave;
        final No pai;
        final List<String> linhas = new ArrayList<>();

        No(Tipo tipo, String identificador, String chave, No pai) {
            this.tipo = tipo;
            this.identificador = identificador;
            this.chave = chave;
            this.pai = pai;
        }
    }
}