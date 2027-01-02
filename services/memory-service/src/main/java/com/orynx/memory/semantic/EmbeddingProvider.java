package com.orynx.memory.semantic;

import java.util.List;

/**
 * Provider-neutral embedding abstraction.
 * Live semantic search requires a real configured provider; never fabricate mock vectors in production.
 */
public interface EmbeddingProvider {

    boolean isAvailable();

    String providerName();

    String modelName();

    int dimensions();

    float[] embed(String text);

    /** Generates a document/passage embedding for indexing (defaults to {@link #embed(String)}). */
    default float[] embedPassage(String text) {
        return embed(text);
    }

    /** Generates a search/query embedding for retrieval (defaults to {@link #embed(String)}). */
    default float[] embedQuery(String text) {
        return embed(text);
    }

    List<float[]> embedBatch(List<String> texts);
}
