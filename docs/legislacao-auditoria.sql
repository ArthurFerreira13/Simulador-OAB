-- Auditoria pós-ingestão do módulo legislacao (schema public).
-- Rode depois de cada carga. Resultados esperados estão em cada bloco.

-- 4.1 Inventário: uma linha por norma, com o documento hoje PUBLICADO.
--     (agregações separadas: juntar documento x dispositivo x versão numa só consulta multiplica as contagens)
WITH disp AS (
    SELECT d.norma_id,
           count(*)                                  AS total_dispositivos,
           count(*) FILTER (WHERE d.tipo = 'ARTIGO') AS total_artigos
    FROM legislacao_dispositivo d
    GROUP BY d.norma_id
), vers AS (
    SELECT d.norma_id,
           count(*)                         AS total_versoes,
           count(*) FILTER (WHERE v.atual)  AS versoes_atuais
    FROM legislacao_dispositivo d
             JOIN legislacao_versao_dispositivo v ON v.dispositivo_id = d.id
    GROUP BY d.norma_id
), publicado AS (
    SELECT DISTINCT ON (j.norma_id)
    j.norma_id, f.fonte, f.url, f.consolidado, f.coletado_em
FROM legislacao_ingestao_job j
    JOIN legislacao_documento_fonte f ON f.id = j.documento_id
WHERE j.estado = 'PUBLISHED'
ORDER BY j.norma_id, j.finalizado_em DESC NULLS LAST, j.criado_em DESC
    )
SELECT n.especie, n.numero, n.ano, n.nome_curto,
       p.fonte, p.url AS url_efetiva, p.consolidado, p.coletado_em,
       COALESCE(d.total_dispositivos, 0) AS total_dispositivos,
       COALESCE(d.total_artigos, 0)      AS total_artigos,
       COALESCE(v.total_versoes, 0)      AS total_versoes,
       COALESCE(v.versoes_atuais, 0)     AS versoes_atuais
FROM legislacao_norma n
         LEFT JOIN disp      d ON d.norma_id = n.id
         LEFT JOIN vers      v ON v.norma_id = n.id
         LEFT JOIN publicado p ON p.norma_id = n.id
ORDER BY n.especie, n.ano, n.numero;

-- 4.2 Situação das versões ATUAIS por norma.
--     Fonte não compilada deve ter 'unknown' alto e 'vigentes' = 0; fonte compilada, o contrário.
SELECT n.nome_curto,
       count(*)                                          AS versoes_atuais,
       count(*) FILTER (WHERE v.situacao = 'VIGENTE')    AS vigentes,
    count(*) FILTER (WHERE v.situacao = 'UNKNOWN')    AS unknown,
       count(*) FILTER (WHERE v.situacao = 'REVOGADO')   AS revogados,
       count(*) FILTER (WHERE v.situacao = 'VETADO')     AS vetados
FROM legislacao_norma n
    JOIN legislacao_dispositivo d ON d.norma_id = n.id
    JOIN legislacao_versao_dispositivo v ON v.dispositivo_id = d.id AND v.atual
GROUP BY n.id, n.nome_curto
ORDER BY n.nome_curto;

-- 4.3 Jobs: estado de cada ingestão (id é UUID, então ordene por data, não por id).
SELECT j.criado_em, n.nome_curto, j.estado, j.etapa, j.tentativas, j.finalizado_em, left(j.erro, 200) AS erro
FROM legislacao_ingestao_job j
    JOIN legislacao_norma n ON n.id = j.norma_id
ORDER BY j.criado_em DESC
    LIMIT 50;

-- 5.1 Deve voltar ZERO linhas: normas sem dispositivos.
SELECT n.nome_curto FROM legislacao_norma n
WHERE NOT EXISTS (SELECT 1 FROM legislacao_dispositivo d WHERE d.norma_id = n.id);

-- 5.2 Deve voltar ZERO linhas: URL efetiva suspeita (página SPA do Senado, /textocompilado, endpoint da API).
SELECT n.nome_curto, f.url
FROM legislacao_documento_fonte f
         JOIN legislacao_norma n ON n.id = f.norma_id
WHERE f.url IS NULL
   OR f.url ~ '/textocompilado/?$'
    OR f.url LIKE 'https://legis.senado.leg.br/norma/%'
    OR f.url LIKE '%/dadosabertos/%';

-- 5.3 Deve voltar ZERO linhas: jobs com falha ou ainda em andamento.
SELECT n.nome_curto, j.estado, j.criado_em, left(j.erro, 200) AS erro
FROM legislacao_ingestao_job j
    JOIN legislacao_norma n ON n.id = j.norma_id
WHERE j.estado IN ('FAILED', 'PENDING', 'FETCHED', 'PARSING', 'PARSED', 'EMBEDDING', 'VALIDATING')
ORDER BY j.criado_em DESC;

-- 5.4 Contagem de normas para comparar com o universo esperado.
SELECT count(*) AS total_normas FROM legislacao_norma;