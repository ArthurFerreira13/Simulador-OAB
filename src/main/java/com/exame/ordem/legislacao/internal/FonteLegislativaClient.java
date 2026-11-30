package com.exame.ordem.legislacao.internal;

import com.exame.ordem.legislacao.config.LegislacaoIngestaoProperties;
import com.exame.ordem.legislacao.service.FonteLegislativa;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
class FonteLegislativaClient implements FonteLegislativa {

    private static final Logger log = LoggerFactory.getLogger(FonteLegislativaClient.class);
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern CHARSET = Pattern.compile("charset=\"?([\\w-]+)", Pattern.CASE_INSENSITIVE);

    private final Path cacheDir;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final long intervaloMs;
    private final List<Duration> backoff;
    private final Duration retryAfterMaximo;
    private final Map<String, List<String>> urlsAlternativasPorChave = new ConcurrentHashMap<>();

    /** Serializa as chamadas de rede (concorrência 1) e guarda o instante da última, para o intervalo mínimo. */
    private final Object ritmo = new Object();
    private long ultimaChamadaNanos = 0L;
    private boolean houveChamada = false;

    FonteLegislativaClient(LegislacaoIngestaoProperties props) {
        this.cacheDir = props.diretorioCache();
        this.requestTimeout = props.requestTimeout();
        this.intervaloMs = props.intervaloRequisicoes().toMillis();
        this.backoff = props.backoff();
        this.retryAfterMaximo = props.retryAfterMaximo();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(props.connectTimeout())
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .build();
    }

    void registrarUrlsAlternativas(String chaveCache, List<String> urls) {
        if (chaveCache != null && !chaveCache.isBlank() && urls != null && !urls.isEmpty()) {
            urlsAlternativasPorChave.put(chaveCache, List.copyOf(urls));
        }
    }

    @Override
    public ResultadoColeta obterConteudo(String url, Path fallbackLocal, String chaveCache) {
        Path arquivoCache = resolverArquivoCache(chaveCache);
        Path arquivoMetaUrl = resolverArquivoMetaUrl(chaveCache);

        if (arquivoCache != null && Files.exists(arquivoCache)) {
            try {
                String emCache = Files.readString(arquivoCache, StandardCharsets.UTF_8);
                if (conteudoValido(emCache, chaveCache)) {
                    String urlCache = lerUrlCache(arquivoMetaUrl, url);
                    return new ResultadoColeta(emCache, urlCache);
                }
            } catch (IOException e) {
                log.warn("Falha ao ler cache {}: {}", arquivoCache, e.getMessage());
            }
        }

        Set<String> candidatas = new LinkedHashSet<>();
        if (url != null && !url.isBlank()) {
            candidatas.add(url.trim());
        }
        if (chaveCache != null) {
            List<String> extras = urlsAlternativasPorChave.get(chaveCache);
            if (extras != null) {
                candidatas.addAll(extras);
            }
        }

        for (String candidata : candidatas) {
            String remoto = baixarComRetries(candidata);
            if (conteudoValido(remoto, chaveCache)) {
                salvarCache(arquivoCache, arquivoMetaUrl, remoto, candidata);
                return new ResultadoColeta(remoto, candidata);
            }
            if (remoto != null && !remoto.isBlank()) {
                String trecho = remoto.replaceAll("\\s+", " ").trim();
                if (trecho.length() > 200) {
                    trecho = trecho.substring(0, 200) + "...";
                }
                log.warn("Conteúdo descartado de {} (chave={}): {}", candidata, chaveCache, trecho);
            }
        }

        if (fallbackLocal != null && Files.exists(fallbackLocal)) {
            try {
                String local = Files.readString(fallbackLocal, StandardCharsets.UTF_8);
                if (!local.isBlank()) {
                    String urlLocal = (url != null && !url.isBlank()) ? url.trim() : fallbackLocal.toUri().toString();
                    log.info("Usando fallback local para '{}': {}", chaveCache, fallbackLocal);
                    salvarCache(arquivoCache, arquivoMetaUrl, local, urlLocal);
                    return new ResultadoColeta(local, urlLocal);
                }
            } catch (IOException e) {
                log.warn("Falha ao ler fallback local {}: {}", fallbackLocal, e.getMessage());
            }
        }

        throw new IllegalStateException("Sem fonte disponível para '" + chaveCache + "'. URLs tentadas: " + new ArrayList<>(candidatas));
    }

    private boolean conteudoValido(String conteudo, String chaveCache) {
        if (conteudo == null || conteudo.isBlank()) {
            return false;
        }
        if (chaveCache != null && (chaveCache.startsWith("SENADO_LISTA_") || chaveCache.startsWith("SENADO_DETALHE_"))) {
            String ini = conteudo.stripLeading();
            return ini.startsWith("{") || ini.startsWith("[");
        }
        String lower = conteudo.toLowerCase(Locale.ROOT);
        if (lower.contains("<app-root") && !lower.contains("art.")) {
            return false;
        }
        return conteudo.length() >= 200 && (lower.contains("art.") || lower.contains("ementa") || lower.contains("<html") || lower.contains("<p"));
    }

    /** HTTP que não foi 2xx; guarda o status e o Retry-After (em segundos) quando a fonte informou. */
    private static final class HttpStatusException extends IOException {
        private final int status;
        private final Long retryAfterSegundos;

        HttpStatusException(int status, Long retryAfterSegundos) {
            super("HTTP " + status);
            this.status = status;
            this.retryAfterSegundos = retryAfterSegundos;
        }

        /** 4xx (exceto 408 e 429) não melhora com nova tentativa. */
        boolean definitivo() {
            return status >= 400 && status < 500 && status != 408 && status != 429;
        }
    }

    /**
     * Tenta baixar com pausa entre chamadas e backoff (5s, 15s, 30s por padrão) em 429/5xx/falha de rede,
     * respeitando Retry-After. Devolve null quando esgota as tentativas ou a fonte não existe (4xx).
     */
    private String baixarComRetries(String url) {
        for (int tentativa = 0; tentativa <= backoff.size(); tentativa++) {
            Duration espera;
            try {
                aguardarRitmo();
                return baixarViaHttp(url);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (HttpStatusException e) {
                if (e.definitivo()) {
                    log.info("Fonte indisponível em {} ({}); sem novas tentativas.", url, e.getMessage());
                    return null;
                }
                espera = e.retryAfterSegundos != null
                        ? min(Duration.ofSeconds(e.retryAfterSegundos), retryAfterMaximo)
                        : null;
                log.warn("{} em {} (tentativa {}/{})", e.getMessage(), url, tentativa + 1, backoff.size() + 1);
            } catch (IllegalArgumentException e) {
                log.warn("URL inválida '{}': {}", url, e.getMessage());
                return null;
            } catch (IOException e) {
                espera = null;
                log.warn("Falha de rede em {} (tentativa {}/{}): {}", url, tentativa + 1, backoff.size() + 1, e.getMessage());
            }

            if (tentativa == backoff.size()) {
                return null;
            }
            Duration pausa = espera != null ? espera : backoff.get(tentativa);
            try {
                Thread.sleep(pausa.toMillis());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    /** Garante o intervalo mínimo desde a última chamada de rede. O lock também limita a 1 chamada por vez. */
    private void aguardarRitmo() throws InterruptedException {
        synchronized (ritmo) {
            if (intervaloMs > 0 && houveChamada) {
                long decorridoMs = (System.nanoTime() - ultimaChamadaNanos) / 1_000_000L;
                long falta = intervaloMs - decorridoMs;
                if (falta > 0) {
                    Thread.sleep(falta);
                }
            }
            houveChamada = true;
            ultimaChamadaNanos = System.nanoTime();
        }
    }

    private String baixarViaHttp(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(requestTimeout)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml,application/json;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")
                .GET()
                .build();

        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() / 100 != 2) {
            Long retryAfter = response.headers().firstValue("Retry-After").map(v -> {
                try {
                    return Long.valueOf(Math.max(0L, Long.parseLong(v.trim())));
                } catch (NumberFormatException e) {
                    return null; // data HTTP: ignora e usa o backoff
                }
            }).orElse(null);
            try {
                response.body().close();
            } catch (IOException ignorado) {
                // só liberando a conexão
            }
            marcarFimDaChamada();
            throw new HttpStatusException(response.statusCode(), retryAfter);
        }
        Charset charset = response.headers().firstValue("Content-Type")
                .map(FonteLegislativaClient::charsetDe).orElse(null);
        byte[] bytes;
        try {
            bytes = lerBytesResiliente(response.body(), charset);
        } finally {
            marcarFimDaChamada(); // o intervalo conta a partir do FIM da resposta
        }
        if (bytes.length == 0) {
            throw new IOException("Corpo vazio (0 bytes)");
        }
        return decodificarBytes(bytes, charset);
    }

    private void marcarFimDaChamada() {
        synchronized (ritmo) {
            ultimaChamadaNanos = System.nanoTime();
        }
    }

    /**
     * Lê o corpo inteiro. Alguns servidores encerram a conexão antes do terminador do transfer-encoding
     * chunked; se o HTML já chegou completo ({@code </html>} ou {@code </body>}), aproveita o que veio.
     */
    private byte[] lerBytesResiliente(InputStream in, Charset charset) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        try (in) {
            int lidos;
            while ((lidos = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, lidos);
            }
            return buffer.toByteArray();
        } catch (IOException e) {
            byte[] parciais = buffer.toByteArray();
            if (parciais.length > 0) {
                String texto = decodificarBytes(parciais, charset).toLowerCase(Locale.ROOT);
                if (texto.contains("</html>") || texto.contains("</body>")) {
                    log.warn("Conexão encerrada antes do fim do corpo, mas o HTML completo já chegou ({} bytes).", parciais.length);
                    return parciais;
                }
            }
            throw e;
        }
    }

    private static Charset charsetDe(String contentType) {
        Matcher m = CHARSET.matcher(contentType);
        if (!m.find()) {
            return null;
        }
        try {
            return Charset.forName(m.group(1).trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String decodificarBytes(byte[] bytes, Charset declarado) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (declarado != null) {
            return new String(bytes, declarado);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("windows-1252"));
        }
    }

    private Path resolverArquivoCache(String chaveCache) {
        if (chaveCache == null || chaveCache.isBlank()) {
            return null;
        }
        String sanitizado = chaveCache.replaceAll("[^a-zA-Z0-9._-]", "_");
        return cacheDir.resolve(sanitizado + ".txt");
    }

    private Path resolverArquivoMetaUrl(String chaveCache) {
        if (chaveCache == null || chaveCache.isBlank()) {
            return null;
        }
        String sanitizado = chaveCache.replaceAll("[^a-zA-Z0-9._-]", "_");
        return cacheDir.resolve(sanitizado + ".url");
    }

    private String lerUrlCache(Path arquivoMetaUrl, String fallbackUrl) {
        if (arquivoMetaUrl != null && Files.exists(arquivoMetaUrl)) {
            try {
                String salva = Files.readString(arquivoMetaUrl, StandardCharsets.UTF_8).trim();
                if (!salva.isBlank()) {
                    return salva;
                }
            } catch (IOException ignored) {
            }
        }
        return fallbackUrl;
    }

    private void salvarCache(Path arquivo, Path arquivoMetaUrl, String conteudo, String urlEfetiva) {
        if (arquivo == null || conteudo == null || conteudo.isBlank()) {
            return;
        }
        try {
            Files.createDirectories(arquivo.getParent());
            Files.writeString(arquivo, conteudo, StandardCharsets.UTF_8);
            if (arquivoMetaUrl != null && urlEfetiva != null && !urlEfetiva.isBlank()) {
                Files.writeString(arquivoMetaUrl, urlEfetiva.trim(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            log.warn("Não foi possível salvar cache em {}: {}", arquivo, e.getMessage());
        }
    }
}