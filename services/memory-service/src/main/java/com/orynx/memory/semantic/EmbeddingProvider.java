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

    List<float[]> embedBatch(List<String> texts);
}
