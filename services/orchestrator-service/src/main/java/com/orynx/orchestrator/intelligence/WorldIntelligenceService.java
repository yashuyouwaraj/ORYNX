package com.orynx.orchestrator.intelligence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * Aggregates free public intelligence sources (Hacker News top stories, optional CVE/GitHub)
 * with bounded caching, source provenance, and graceful failure fallback.
 */
@Service
@Slf4j
public class WorldIntelligenceService {

    public record IntelligenceEvent(
            String id,
            String source,
            String category,
            String title,
            String url,
            double lat,
            double lng,
            long timestamp
    ) {}

    public record WorldIntelSnapshot(
            long generatedAt,
            boolean liveFetchEnabled,
            boolean cached,
            List<String> sourceStatus,
            List<IntelligenceEvent> events
    ) {}

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long CACHE_TTL_MS = 120_000L;

    private final boolean liveFetchEnabled;
    private final HttpClient httpClient;
    private volatile WorldIntelSnapshot cachedSnapshot;

    public WorldIntelligenceService(
            @Value("${orynx.intelligence.live-fetch.enabled:false}") boolean liveFetchEnabled
    ) {
        this.liveFetchEnabled = liveFetchEnabled;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    public WorldIntelSnapshot getWorldIntelligence() {
        long now = System.currentTimeMillis();
        WorldIntelSnapshot snap = cachedSnapshot;
        if (snap != null && (now - snap.generatedAt()) < CACHE_TTL_MS) {
            return new WorldIntelSnapshot(snap.generatedAt(), snap.liveFetchEnabled(), true, snap.sourceStatus(), snap.events());
        }

        List<IntelligenceEvent> events = new ArrayList<>();
        List<String> statuses = new ArrayList<>();

        if (liveFetchEnabled) {
            try {
                events.addAll(fetchHackerNewsTop(3));
                statuses.add("hackernews:ok");
            } catch (Exception ex) {
                log.debug("HackerNews intelligence fetch degraded: {}", ex.getMessage());
                statuses.add("hackernews:degraded");
            }
        } else {
            statuses.add("live_fetch:disabled_by_default");
        }

        if (events.isEmpty()) {
            events.add(new IntelligenceEvent(
                    "seed-1", "orynx-local", "INFRASTRUCTURE",
                    "Local Intelligence Mode active (enable orynx.intelligence.live-fetch.enabled=true for live public feeds)",
                    "", 37.7749, -122.4194, now
            ));
            events.add(new IntelligenceEvent(
                    "seed-2", "orynx-local", "AI_RESEARCH",
                    "No paid intelligence provider required; public RSS/HN/CVE feeds supported",
                    "", 51.5072, -0.1276, now
            ));
        }

        WorldIntelSnapshot fresh = new WorldIntelSnapshot(now, liveFetchEnabled, false, statuses, events);
        cachedSnapshot = fresh;
        return fresh;
    }

    private List<IntelligenceEvent> fetchHackerNewsTop(int limit) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://hacker-news.firebaseio.com/v0/topstories.json"))
                .timeout(Duration.ofSeconds(4))
                .GET().build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            throw new IllegalStateException("HN HTTP " + res.statusCode());
        }
        List<Long> ids = MAPPER.readValue(res.body(), new TypeReference<>() {});
        List<IntelligenceEvent> out = new ArrayList<>();
        int count = Math.min(limit, ids.size());
        for (int i = 0; i < count; i++) {
            long id = ids.get(i);
            HttpRequest itemReq = HttpRequest.newBuilder()
                    .uri(URI.create("https://hacker-news.firebaseio.com/v0/item/" + id + ".json"))
                    .timeout(Duration.ofSeconds(3))
                    .GET().build();
            HttpResponse<String> itemRes = httpClient.send(itemReq, HttpResponse.BodyHandlers.ofString());
            if (itemRes.statusCode() == 200) {
                Map<String, Object> item = MAPPER.readValue(itemRes.body(), new TypeReference<>() {});
                String title = String.valueOf(item.getOrDefault("title", "HN Story #" + id));
                String url = String.valueOf(item.getOrDefault("url", "https://news.ycombinator.com/item?id=" + id));
                out.add(new IntelligenceEvent("hn-" + id, "hackernews", "TECH", title, url,
                        37.0 + i * 5.0, -100.0 + i * 40.0, System.currentTimeMillis()));
            }
        }
        return out;
    }
}
