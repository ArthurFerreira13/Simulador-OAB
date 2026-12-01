package com.exame.ordem.legislacao.controller;

import com.exame.ordem.legislacao.service.LegislacaoCargaService;
import com.exame.ordem.legislacao.service.LegislacaoCargaService.StatusCarga;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Disparador da carga de legislação (só ADMIN: a regra /api/admin/** vem do SecurityConfig).
 * POST inicia em segundo plano e responde 202; GET mostra o andamento.
 */
@RestController
@RequestMapping("/api/admin/legislacao/ingestao")
public class LegislacaoIngestaoController {

    private final LegislacaoCargaService cargaService;

    LegislacaoIngestaoController(LegislacaoCargaService cargaService) {
        this.cargaService = cargaService;
    }

    /**
     * Ex.: POST /api/admin/legislacao/ingestao?normas=LINDB&normas=CLT&embeddings=false (sem "normas" = todas).
     * Com {@code reprocessar=true} reaplica o parser mesmo se o texto da fonte não mudou.
     */
    @PostMapping
    public ResponseEntity<StatusCarga> iniciar(
            @RequestParam(defaultValue = "false") boolean embeddings,
            @RequestParam(defaultValue = "false") boolean reprocessar,
            @RequestParam(required = false) List<String> normas) {
        boolean iniciou = cargaService.iniciar(embeddings, normas, reprocessar);
        return ResponseEntity.status(iniciou ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT).body(cargaService.status());
    }

    @GetMapping
    public StatusCarga status() {
        return cargaService.status();
    }
}