package com.exame.ordem.legislacao.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

@ConfigurationProperties(prefix = "app.legislacao.ingestao")
public record LegislacaoIngestaoProperties(
        Path diretorioCache,
        int maxTentativas,
        Duration intervaloBase,
        Duration connectTimeout,
        Duration requestTimeout,
        /** Job em andamento sem atividade por mais que isso é considerado órfão (processo caiu no meio). */
        Duration jobTimeout,
        /** Pausa mínima entre chamadas de REDE à fonte (cache em disco não conta). 0 desliga (testes). */
        Duration intervaloRequisicoes,
        /** Esperas entre tentativas após HTTP 429/5xx ou falha de rede; o tamanho da lista define as retentativas. */
        List<Duration> backoff,
        /** Teto para o cabeçalho Retry-After, para um valor absurdo da fonte não travar a ingestão. */
        Duration retryAfterMaximo
) {
    public LegislacaoIngestaoProperties {
        diretorioCache = diretorioCache != null ? diretorioCache : Path.of("data/cache-legislacao");
        maxTentativas = maxTentativas > 0 ? maxTentativas : 3;
        intervaloBase = intervaloBase != null ? intervaloBase : Duration.ofSeconds(2);
        connectTimeout = connectTimeout != null ? connectTimeout : Duration.ofSeconds(15);
        requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(30);
        jobTimeout = jobTimeout != null && jobTimeout.isPositive() ? jobTimeout : Duration.ofMinutes(15);
        intervaloRequisicoes = intervaloRequisicoes != null && !intervaloRequisicoes.isNegative()
                ? intervaloRequisicoes : Duration.ofMillis(900);
        backoff = backoff != null && !backoff.isEmpty()
                ? List.copyOf(backoff)
                : List.of(Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(30));
        retryAfterMaximo = retryAfterMaximo != null && retryAfterMaximo.isPositive()
                ? retryAfterMaximo : Duration.ofMinutes(2);
    }
}