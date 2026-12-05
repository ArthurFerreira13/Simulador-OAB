package com.exame.ordem.legislacao.internal;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Normalizações de texto usadas na resolução de referências e de apelidos de normas. */
public final class TextoBusca {

    /** Sigla/palavra seguida de ano com 4 dígitos (19xx/20xx): "cc 2002", "cpc 2015". */
    private static final Pattern PALAVRA_ANO_4_DIGITOS =
            Pattern.compile("\\b(\\p{L}+) (?:19|20)(\\d{2})\\b");

    private TextoBusca() {}

    /** Minúsculas e sem acento, preservando pontuação (útil para ler "art. 121-A"). */
    public static String minusculoSemAcento(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    }

    /** Minúsculas, sem acento e sem pontuação, com espaços simples (forma dos apelidos). */
    public static String normalizar(String s) {
        return minusculoSemAcento(s).replaceAll("[\\s\\p{Punct}]+", " ").trim();
    }

    /**
     * Forma de COMPARAÇÃO entre o texto do aluno e os apelidos: {@link #normalizar(String)} e,
     * em seguida, ano com 4 dígitos depois de uma palavra vira 2 dígitos ("CC/2002" e "cc 02"
     * ficam iguais a "cc 02"; "CPC/2015" e "cpc 15" ficam "cpc 15").
     *
     * <p>Deve ser aplicada aos DOIS lados (pergunta e apelido). Serve só para achar a norma: a
     * extração do número do artigo usa {@link #minusculoSemAcento(String)} e não é afetada.
     * {@link #normalizar(String)} não muda, porque grava {@code alias_normalizado} na ingestão.
     */
    public static String normalizarParaAlias(String s) {
        return PALAVRA_ANO_4_DIGITOS.matcher(normalizar(s)).replaceAll("$1 $2");
    }
}