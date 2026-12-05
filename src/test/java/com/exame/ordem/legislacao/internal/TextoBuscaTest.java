package com.exame.ordem.legislacao.internal;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TextoBuscaTest {

    @Test
    void normalizarRemovePontuacaoEAcentoSemMexerNosAnos() {
        assertThat(TextoBusca.normalizar("Art. 121 do CP.")).isEqualTo("art 121 do cp");
        assertThat(TextoBusca.normalizar("CC/2002")).isEqualTo("cc 2002");
        assertThat(TextoBusca.normalizar("Código  de Processo Civil")).isEqualTo("codigo de processo civil");
    }

    @Test
    void anoComQuatroDigitosViraDoisAposSigla() {
        assertThat(TextoBusca.normalizarParaAlias("CC/2002")).isEqualTo("cc 02");
        assertThat(TextoBusca.normalizarParaAlias("CPC/2015")).isEqualTo("cpc 15");
        assertThat(TextoBusca.normalizarParaAlias("Código Civil 2002")).isEqualTo("codigo civil 02");
    }

    @Test
    void anoComDoisDigitosEApelidoJaCadastradoFicamIguais() {
        assertThat(TextoBusca.normalizarParaAlias("cc 02")).isEqualTo("cc 02");
        assertThat(TextoBusca.normalizarParaAlias("CPC/15")).isEqualTo("cpc 15");
        assertThat(TextoBusca.normalizarParaAlias("cc 2002")).isEqualTo(TextoBusca.normalizarParaAlias("cc 02"));
    }

    @Test
    void siglaCurtaComPontoFinalNaoAtrapalha() {
        assertThat(TextoBusca.normalizarParaAlias("O que diz o art. 121 CP.")).isEqualTo("o que diz o art 121 cp");
        assertThat(TextoBusca.normalizarParaAlias("art. 5º da CF?")).isEqualTo("art 5\u00ba da cf");
    }

    @Test
    void numeroSemPalavraAntesNaoEhTocado() {
        assertThat(TextoBusca.normalizarParaAlias("2015")).isEqualTo("2015");
        assertThat(TextoBusca.normalizarParaAlias("Lei 8.069/1990")).isEqualTo("lei 8 069 1990");
    }
}