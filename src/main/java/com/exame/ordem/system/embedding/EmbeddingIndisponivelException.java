package com.exame.ordem.system.embedding;

/** A fila de embeddings estourou o tempo de espera. Quem chama degrada (sem RAG / sem cache semântico). */
class EmbeddingIndisponivelException extends RuntimeException {
    EmbeddingIndisponivelException(String mensagem) {
        super(mensagem);
    }
}
