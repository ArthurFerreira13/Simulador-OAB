package com.exame.ordem.tutor.service;

import com.exame.ordem.usuarios.PoliticaAcessoService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class LimitesPolicy {

    public static final int LIMITE_PAGO_MSG = 200;
    public static final long LIMITE_PAGO_TOKENS = 300_000L;

    private final PoliticaAcessoService politicaAcesso;
    private final Cache<Long, Limites> cache = Caffeine.newBuilder()
            .maximumSize(100_000)
            .expireAfterWrite(Duration.ofSeconds(30))
            .build();

    public LimitesPolicy(PoliticaAcessoService politicaAcesso) {
        this.politicaAcesso = politicaAcesso;
    }

    public Limites para(Long usuarioId) {
        return cache.get(usuarioId, this::calcular);
    }

    private Limites calcular(Long usuarioId) {
        return switch (politicaAcesso.estadoDe(usuarioId)) {
            case PAGO -> new Limites(LIMITE_PAGO_MSG, LIMITE_PAGO_TOKENS);
            // COTA LIBERADA PARA TESTES (TRIAL E GRATUITO)
            case TRIAL, GRATUITO -> new Limites(Integer.MAX_VALUE, Long.MAX_VALUE);
        };
    }

    public record Limites(int mensagens, long tokens) {}
}