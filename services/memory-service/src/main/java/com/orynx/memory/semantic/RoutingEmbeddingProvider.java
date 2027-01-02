package com.orynx.memory.semantic;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * Selects the explicitly configured {@link EmbeddingProvider} without ever silently
 * falling back between providers (e.g., never routes {@code local} traffic to {@code nvidia}).
 */
@Primary
@Component
public class RoutingEmbeddingProvider implements EmbeddingProvider {

    private final SemanticMemoryProperties properties;
    private final LocalEmbeddingProvider localProvider;
    private final NvidiaEmbeddingProvider nvidiaProvider;

    public RoutingEmbeddingProvider(
            SemanticMemoryProperties properties,
            LocalEmbeddingProvider localProvider,
            NvidiaEmbeddingProvider nvidiaProvider
    ) {
        this.properties = properties;
        this.localProvider = localProvider;
        this.nvidiaProvider = nvidiaProvider;
    }

    private EmbeddingProvider active() {
        String p = properties.getEmbeddingProvider() == null
                ? "none"
                : properties.getEmbeddingProvider().trim().toLowerCase(Locale.ROOT);
        if ("local".equals(p)) {
            return localProvider;
        }
        if ("nvidia".equals(p)) {
            return nvidiaProvider;
        }
        return null;
    }

    @Override
    public boolean isAvailable() {
        EmbeddingProvider a = active();
        return a != null && a.isAvailable();
    }

    @Override
    public String providerName() {
        EmbeddingProvider a = active();
        return a != null ? a.providerName() : "none";
    }

    @Override
    public String modelName() {
        EmbeddingProvider a = active();
        return a != null ? a.modelName() : "";
    }

    @Override
    public int dimensions() {
        EmbeddingProvider a = active();
        return a != null ? a.dimensions() : 0;
    }

    @Override
    public float[] embed(String text) {
        return requireActive().embed(text);
    }

    @Override
    public float[] embedPassage(String text) {
        return requireActive().embedPassage(text);
    }

    @Override
    public float[] embedQuery(String text) {
        return requireActive().embedQuery(text);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        return requireActive().embedBatch(texts);
    }

    private EmbeddingProvider requireActive() {
        EmbeddingProvider a = active();
        if (a == null || !a.isAvailable()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "No embedding provider configured");
        }
        return a;
    }
}
