package com.exame.ordem.legislacao.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Onde buscar o TEXTO integral de normas conhecidas. A API lista.json do Senado devolve só metadados
 * (tipo, número, ementa...) e a página {@code legis.senado.leg.br/norma/{id}} é uma SPA sem o texto no HTML,
 * então o texto vem do Planalto (versão compilada, com as notas "Redação dada..."/"Revogado...").
 * Chave: ESPECIE:numero:ano (a mesma espécie da V25).
 */
final class FontesTextoOficiais {

    record Fonte(String url, boolean consolidado) {}

    private static final String P = "https://www.planalto.gov.br/ccivil_03/";

    private static final Map<String, Fonte> FONTES = Map.ofEntries(
            Map.entry("CONSTITUICAO::1988", new Fonte(P + "constituicao/constituicaocompilado.htm", true)),
            Map.entry("DECRETO_LEI:4657:1942", new Fonte(P + "decreto-lei/del4657compilado.htm", true)),
            Map.entry("DECRETO_LEI:2848:1940", new Fonte(P + "decreto-lei/del2848compilado.htm", true)),
            Map.entry("DECRETO_LEI:3689:1941", new Fonte(P + "decreto-lei/del3689compilado.htm", true)),
            Map.entry("DECRETO_LEI:5452:1943", new Fonte(P + "decreto-lei/del5452.htm", true)),
            Map.entry("LEI:8906:1994", new Fonte(P + "leis/l8906.htm", true)),
            Map.entry("LEI:8078:1990", new Fonte(P + "leis/l8078compilado.htm", true)),
            Map.entry("LEI:5172:1966", new Fonte(P + "leis/l5172compilado.htm", true)),
            Map.entry("LEI:10406:2002", new Fonte(P + "leis/2002/l10406compilada.htm", true)),
            Map.entry("LEI:13105:2015", new Fonte(P + "_ato2015-2018/2015/lei/l13105.htm", true)),
            Map.entry("LEI:8069:1990", new Fonte(P + "leis/l8069.htm", true))
    );

    private FontesTextoOficiais() {}

    static Optional<Fonte> para(String especie, String numero, Integer ano) {
        if (especie == null) return Optional.empty();
        String chave = especie + ":" + (numero == null ? "" : numero) + ":" + (ano == null ? "" : ano);
        return Optional.ofNullable(FONTES.get(chave));
    }

    /**
     * Palpites de URL do Planalto para normas fora da lista conhecida (melhor esforço: o Planalto não tem
     * padrão único). URL que não existir devolve 404 e é descartada sem retry. Nunca é tratada como
     * consolidada por presunção; só o nome da URL ("compilad[ao]") a marca assim.
     */
    static List<String> genericas(String especie, String numero, Integer ano) {
        List<String> urls = new ArrayList<>();
        if (especie == null || numero == null || numero.isBlank()) return urls;
        String n = numero.trim();
        switch (especie) {
            case "DECRETO_LEI" -> {
                urls.add(P + "decreto-lei/del" + n + "compilado.htm");
                urls.add(P + "decreto-lei/del" + n + ".htm");
            }
            case "LEI_COMPLEMENTAR" -> {
                urls.add(P + "leis/lcp/lcp" + n + "compilado.htm");
                urls.add(P + "leis/lcp/lcp" + n + ".htm");
            }
            case "LEI" -> {
                if (ano == null) {
                    urls.add(P + "leis/l" + n + ".htm");
                } else if (ano < 2000) {
                    urls.add(P + "leis/l" + n + "compilado.htm");
                    urls.add(P + "leis/l" + n + ".htm");
                } else if (ano <= 2003) {
                    urls.add(P + "leis/" + ano + "/l" + n + "compilada.htm");
                    urls.add(P + "leis/" + ano + "/l" + n + ".htm");
                } else if (ano <= 2006) {
                    urls.add(P + "_Ato2004-2006/" + ano + "/Lei/L" + n + "compilado.htm");
                    urls.add(P + "_Ato2004-2006/" + ano + "/Lei/L" + n + ".htm");
                } else {
                    String ciclo = ano <= 2010 ? "2007-2010" : ano <= 2014 ? "2011-2014" : ano <= 2018 ? "2015-2018"
                            : ano <= 2022 ? "2019-2022" : "2023-2026";
                    urls.add(P + "_ato" + ciclo + "/" + ano + "/lei/l" + n + "compilado.htm");
                    urls.add(P + "_ato" + ciclo + "/" + ano + "/lei/l" + n + ".htm");
                }
            }
            default -> { }
        }
        return urls;
    }
}