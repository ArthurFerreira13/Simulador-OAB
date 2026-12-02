package com.exame.ordem.tutor.service;

import com.exame.ordem.usuarios.PoliticaAcessoService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class LimitesPolicy {

    @Deprecated(forRemoval = false, since = "D08-pendente")
    public static final int LIMITE_PAGO_MSG = 200;
    @Deprecated(forRemoval = false, since = "D08-pendente")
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
        // Regra de produção restaurada: apenas PAGO tem acesso.
        return switch (politicaAcesso.estadoDe(usuarioId)) {
            case PAGO -> new Limites(LIMITE_PAGO_MSG, LIMITE_PAGO_TOKENS);
            case TRIAL, GRATUITO -> new Limites(0, 0);
        };
    }

    public record Limites(int mensagens, long tokens) {}
}