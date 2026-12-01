package com.exame.ordem.legislacao.internal;

import com.exame.ordem.legislacao.internal.EstruturaLegalParser.Dispositivo;
import com.exame.ordem.legislacao.internal.EstruturaLegalParser.Resultado;
import com.exame.ordem.legislacao.internal.EstruturaLegalParser.Tipo;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cobre a regex do quadro de histórico: artigos em vigor cuja linha traz "Redação dada",
 * "revogada", "inclusive" etc. NÃO podem ser descartados; só as linhas reais do histórico.
 */
class EstruturaLegalParserTest {

    private static List<String> chaves(Resultado r) {
        return r.dispositivos().stream().map(Dispositivo::chaveLogica).toList();
    }

    @Test
    void mantemArtigoComRedacaoDadaNaPrimeiraLinha() {
        Resultado r = EstruturaLegalParser.analisar(String.join("\n",
                "Art. 13 - O resultado, de que depende a existência do crime, é imputável a quem lhe deu causa.",
                "Art. 14 - Diz-se o crime: (Redação dada pela Lei nº 7.209, de 11.7.1984)",
                "I - consumado, quando nele se reúnem todos os elementos de sua definição legal;",
                "Art. 15 - Texto qualquer."));

        assertThat(chaves(r)).contains("art-13", "art-14", "art-14/inc-I", "art-15");
    }

    @Test
    void mantemArtigoQueContemPalavraDeHistoricoNoCorpo() {
        Resultado r = EstruturaLegalParser.analisar(String.join("\n",
                "Art. 14. A norma processual não retroagirá, respeitadas as situações consolidadas sob a vigência da norma revogada.",
                "Art. 319. São medidas cautelares diversas da prisão: (Redação dada pela Lei nº 12.403, de 2011)",
                "Art. 5º Todos são iguais perante a lei, inclusive os estrangeiros."));

        assertThat(chaves(r)).contains("art-14", "art-319", "art-5");
        assertThat(r.quantidade(Tipo.ARTIGO)).isEqualTo(3);
    }

    @Test
    void continuaDescartandoLinhasDoQuadroDeHistorico() {
        Resultado r = EstruturaLegalParser.analisar(String.join("\n",
                "Art. 1º Texto do primeiro artigo.",
                "Art. 7 - Alteração",
                "Art. 7, caput, Inciso 21 - Acréscimo Vetado Lei nº 1",
                "§ 2 - Revogação",
                "Art. 2º Texto do segundo artigo."));

        assertThat(chaves(r)).containsExactly("art-1", "art-2");
    }

    @Test
    void artigoSeguidoDeHistoricoNaoPerdeOProximoArtigo() {
        Resultado r = EstruturaLegalParser.analisar(String.join("\n",
                "Art. 1º Primeiro.",
                "Art. 1, caput - Alteração",
                "Art. 2º Segundo.",
                "Art. 3º Terceiro."));

        assertThat(chaves(r)).containsExactly("art-1", "art-2", "art-3");
    }
}