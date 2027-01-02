package com.orynx.execution.handler;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VisionAnalyzeTaskHandlerTest {

    private static final byte[] FAKE_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0, 1, 2
    };

    @Test
    void validatesMimeMagicBytesAndEnforcesHitl() {
        VisionAnalyzeTaskHandler h = new VisionAnalyzeTaskHandler();
        assertEquals("VISION_ANALYZE", h.getTaskType());

        // Bad MIME
        TaskHandlerResult badMime = h.execute(TaskHandlerContext.builder()
                .taskKey("v1").taskType("VISION_ANALYZE")
                .config(Map.of("contentType", "image/svg+xml", "imageBase64", Base64.getEncoder().encodeToString(FAKE_PNG)))
                .build());
        assertFalse(badMime.isSuccess());
        assertFalse(badMime.isRetryable());

        // Mismatched magic bytes
        TaskHandlerResult badMagic = h.execute(TaskHandlerContext.builder()
                .taskKey("v1").taskType("VISION_ANALYZE")
                .config(Map.of("contentType", "image/jpeg", "imageBase64", Base64.getEncoder().encodeToString(FAKE_PNG)))
                .build());
        assertFalse(badMagic.isSuccess());

        // Consequential action pauses for HITL
        TaskHandlerResult pause = h.execute(TaskHandlerContext.builder()
                .taskKey("v1").taskType("VISION_ANALYZE")
                .config(Map.of(
                        "contentType", "image/png",
                        "imageBase64", Base64.getEncoder().encodeToString(FAKE_PNG),
                        "triggersConsequentialAction", true
                ))
                .build());
        assertTrue(pause.isPauseRequested());

        // Valid PNG succeeds locally without paid API key
        TaskHandlerResult ok = h.execute(TaskHandlerContext.builder()
                .taskKey("v1").taskType("VISION_ANALYZE")
                .config(Map.of("contentType", "image/png", "imageBase64", Base64.getEncoder().encodeToString(FAKE_PNG)))
                .build());
        assertTrue(ok.isSuccess());
        assertEquals("local-stub", ok.getOutput().get("provider"));
    }
}
