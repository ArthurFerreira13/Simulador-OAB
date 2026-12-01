package com.exame.ordem.legislacao.internal;

import com.exame.ordem.legislacao.service.PreparadorConteudo;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

@Component
class PreparadorConteudoNorma implements PreparadorConteudo {

    @Override
    public String preparar(String bruto, String formatoEntrada) {
        if (bruto == null || bruto.isBlank()) {
            throw new IllegalArgumentException("Conteúdo da norma veio vazio.");
        }
        String texto;
        if ("HTML".equalsIgnoreCase(formatoEntrada)) {
            Document doc = Jsoup.parse(bruto);
            doc.select("strike, s, del, script, style, noscript, nav, header, footer, aside, form, button, #barra-brasil, .barra-brasil, .breadcrumb, .navbar, .menu, .rodape, .footer").remove();

            Element body = doc.body();
            body.select("br").after("\n");
            body.select("p, div, h1, h2, h3, h4, h5, h6, li, tr, blockquote").before("\n").after("\n");

            texto = body.wholeText();
        } else {
            texto = bruto;
        }

        return normalizarQuebrasLegais(texto);
    }

    private static String normalizarQuebrasLegais(String bruto) {
        String s = bruto
                .replace('\u00A0', ' ')
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("[ \\t\\x0B\\f]+", " ")
                .replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();

        // 1. Rejunta rótulos quebrados pelo HTML antigo do Planalto (ex.: "Art.\n1º" -> "Art. 1º")
        s = s.replaceAll("(?m)^(Art\\.?|§)\\s*\\n+\\s*(\\d+)", "$1 $2");

        // 2. Separa dispositivos que vieram colados na mesma linha após pontuação
        s = s.replaceAll("([.;:])\\s+(Art\\.?\\s*\\d+(?:\\.\\d{3})*\\s*[º°o]?(?:-[A-Z])?\\s*[-–—.]?\\s)", "$1\n$2");
        s = s.replaceAll("([.;:])\\s+(§\\s*\\d+\\s*[º°o]?(?:-[A-Z])?\\s)", "$1\n$2");
        s = s.replaceAll("(?i)([.;:])\\s+(Par[áa]grafo\\s+[úu]nico\\b)", "$1\n$2");
        s = s.replaceAll("([;:])\\s+([IVXLCDM]+(?:\\s*-\\s*[A-Z])?\\s*[-–—]\\s+)", "$1\n$2");
        s = s.replaceAll("([;:])\\s+([a-z]\\)\\s+)", "$1\n$2");

        return s.replaceAll("\\n{3,}", "\n\n").trim();
    }
}