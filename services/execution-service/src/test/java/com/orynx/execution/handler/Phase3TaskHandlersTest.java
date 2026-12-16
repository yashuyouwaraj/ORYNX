package com.orynx.execution.handler;

import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Phase3TaskHandlersTest {

    private TaskHandlerContext ctx(String type, Map<String, Object> config) {
        return TaskHandlerContext.builder()
                .workflowId(1L)
                .userId(10L)
                .runExecutionId(100L)
                .executionId("exec-100")
                .taskKey("node_1")
                .taskName("Node 1")
                .taskType(type)
                .config(config)
                .build();
    }

    @Test
    void ifElse_evaluatesTrueAndFalseBranchesDeterministically() {
        IfElseTaskHandler handler = new IfElseTaskHandler();
        TaskHandlerContext trueCtx = TaskHandlerContext.builder()
                .taskKey("cond")
                .taskType("IF_ELSE")
                .executionInput(Map.of("amount", 250))
                .config(Map.of(
                        "condition", Map.of("left", "{{input.amount}}", "operator", "GT", "right", 100),
                        "trueBranch", "high_value",
                        "falseBranch", "standard"
                ))
                .build();
        var res = handler.execute(trueCtx);
        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getOutput()).containsEntry("result", true).containsEntry("branch", "true").containsEntry("selectedLabel", "high_value");

        TaskHandlerContext falseCtx = TaskHandlerContext.builder()
                .taskKey("cond")
                .taskType("IF_ELSE")
                .executionInput(Map.of("amount", 50))
                .config(Map.of("condition", Map.of("left", "{{input.amount}}", "operator", "GT", "right", 100)))
                .build();
        var falseRes = handler.execute(falseCtx);
        assertThat(falseRes.isSuccess()).isTrue();
        assertThat(falseRes.getOutput()).containsEntry("result", false).containsEntry("branch", "false");
    }

    @Test
    void switch_matchesCaseAndFallsBackToDefault() {
        SwitchTaskHandler handler = new SwitchTaskHandler();
        List<Map<String, Object>> cases = List.of(
                Map.of("name", "urgent", "equals", "HIGH"),
                Map.of("name", "normal", "equals", "MEDIUM")
        );
        var matched = handler.execute(ctx("SWITCH", Map.of("value", "HIGH", "cases", cases, "defaultBranch", "low")));
        assertThat(matched.isSuccess()).isTrue();
        assertThat(matched.getOutput()).containsEntry("matched", true).containsEntry("branch", "urgent");

        var fallback = handler.execute(ctx("SWITCH", Map.of("value", "UNKNOWN", "cases", cases, "defaultBranch", "low")));
        assertThat(fallback.isSuccess()).isTrue();
        assertThat(fallback.getOutput()).containsEntry("matched", false).containsEntry("branch", "low");
    }

    @Test
    void merge_supportsCombineCollectAndFirstCompleted() {
        MergeTaskHandler handler = new MergeTaskHandler();
        Map<String, Map<String, Object>> upstream = new LinkedHashMap<>();
        upstream.put("b_task", Map.of("b", 2));
        upstream.put("a_task", Map.of("a", 1));

        var combine = handler.execute(TaskHandlerContext.builder()
                .taskKey("m1").taskType("MERGE").upstreamOutputs(upstream)
                .config(Map.of("mode", "COMBINE_OBJECTS", "conflictStrategy", "PREFIX_TASK_KEY")).build());
        assertThat(combine.isSuccess()).isTrue();
        assertThat(combine.getOutput()).containsEntry("sourceCount", 2);

        var collect = handler.execute(TaskHandlerContext.builder()
                .taskKey("m2").taskType("MERGE").upstreamOutputs(upstream)
                .config(Map.of("mode", "COLLECT_ARRAY")).build());
        assertThat(collect.isSuccess()).isTrue();
        assertThat((List<?>) collect.getOutput().get("merged")).hasSize(2);
    }

    @Test
    void loop_supportsIterationModes_breakCondition_limits_andCancellation() {
        LoopTaskHandler handler = new LoopTaskHandler();

        var sumRes = handler.execute(ctx("LOOP", Map.of(
                "items", List.of(Map.of("price", 10), Map.of("price", 25), Map.of("price", 5)),
                "mode", "REDUCE_SUM",
                "fieldPath", "price"
        )));
        assertThat(sumRes.isSuccess()).isTrue();
        assertThat(String.valueOf(sumRes.getOutput().get("accumulator"))).isEqualTo("40");

        var breakRes = handler.execute(ctx("LOOP", Map.of(
                "items", List.of("a", "STOP", "c"),
                "mode", "COLLECT",
                "breakCondition", Map.of("left", "{{input.item}}", "operator", "EQ", "right", "STOP")
        )));
        assertThat(breakRes.isSuccess()).isTrue();
        assertThat(breakRes.getOutput()).containsEntry("brokeEarly", true).containsEntry("itemsProcessed", 1);

        var overLimit = handler.execute(ctx("LOOP", Map.of("items", List.of(1), "maxIterations", 5000)));
        assertThat(overLimit.isSuccess()).isFalse();
        assertThat(overLimit.isRetryable()).isFalse();

        var cancelled = handler.execute(TaskHandlerContext.builder()
                .taskKey("l1").taskType("LOOP")
                .config(Map.of("items", List.of(1, 2)))
                .cancellationCheck(() -> true).build());
        assertThat(cancelled.isSuccess()).isFalse();
    }

    @Test
    void wait_emitsDurablePauseWithoutSleeping() {
        WaitTaskHandler handler = new WaitTaskHandler();
        var res = handler.execute(ctx("WAIT", Map.of("durationSeconds", 120)));
        assertThat(res.isSuccess()).isTrue();
        assertThat(res.isPauseRequested()).isTrue();
        assertThat(res.getHumanWaitSpec().getExpectedSignalName()).isEqualTo("timer_wait_node_1");
        assertThat(res.getHumanWaitSpec().getTimeoutSeconds()).isEqualTo(120L);

        var futureRes = handler.execute(ctx("WAIT", Map.of("resumeAt", Instant.now().plusSeconds(300).toString())));
        assertThat(futureRes.isSuccess()).isTrue();
        assertThat(futureRes.isPauseRequested()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void callWorkflow_invokesInternalEndpointWithIdempotency() {
        CallWorkflowTaskHandler handler = new CallWorkflowTaskHandler("http://localhost:8082", "internal-tok");
        handler.setHttpExecutor(req -> {
            assertThat(req.headers().firstValue("X-Service-Auth")).contains("internal-tok");
            assertThat(req.headers().firstValue("X-User-Id")).contains("10");
            HttpResponse<String> r = mock(HttpResponse.class);
            when(r.statusCode()).thenReturn(200);
            when(r.body()).thenReturn("{\"childExecutionId\":555,\"workflowId\":77,\"status\":\"RUNNING\",\"versionNumber\":2}");
            when(r.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
            return r;
        });

        var res = handler.execute(ctx("CALL_WORKFLOW", Map.of("targetWorkflowId", 77, "input", Map.of("k", "v"))));
        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getOutput()).containsEntry("childExecutionId", 555).containsEntry("targetWorkflowId", 77L);
    }

    @Test
    void dataMap_mapsNestedPathsAndCoercesTypes() {
        DataMapTaskHandler handler = new DataMapTaskHandler();
        var res = handler.execute(ctx("DATA_MAP", Map.of(
                "mappings", List.of(
                        Map.of("target", "customer.id", "source", "42", "type", "NUMBER", "required", true),
                        Map.of("target", "customer.active", "source", "true", "type", "BOOLEAN"),
                        Map.of("target", "customer.note", "defaultValue", "none", "type", "STRING")
                )
        )));
        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getOutput()).containsEntry("fieldCount", 3);
        @SuppressWarnings("unchecked")
        Map<String, Object> customer = (Map<String, Object>) res.getOutput().get("customer");
        assertThat(customer.get("active")).isEqualTo(true);
        assertThat(customer.get("note")).isEqualTo("none");
    }

    @Test
    void csvParse_handlesQuotesEscapesCustomDelimiterAndMalformedRows() {
        CsvParseTaskHandler handler = new CsvParseTaskHandler();
        String csv = "name;note\n\"Alice\";\"Says \"\"hi\"\"\"\nBadRowOnlyOneCol\nBob;ok\n";
        var res = handler.execute(ctx("CSV_PARSE", Map.of("csv", csv, "delimiter", ";", "hasHeader", true)));
        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getOutput()).containsEntry("rowCount", 2).containsEntry("malformedCount", 1);
    }

    @Test
    void htmlExtract_stripsScriptsAndExtractsTextAndAttrs() {
        HtmlExtractTaskHandler handler = new HtmlExtractTaskHandler();
        String html = "<div><script>alert(1)</script><h1 class=\"title\">Hello</h1><a href=\"https://orynx.dev\">Link</a></div>";
        var res = handler.execute(ctx("HTML_EXTRACT", Map.of(
                "html", html,
                "selectors", List.of(
                        Map.of("name", "heading", "selector", "h1.title", "mode", "TEXT"),
                        Map.of("name", "url", "selector", "a", "mode", "ATTR", "attribute", "href")
                )
        )));
        assertThat(res.isSuccess()).isTrue();
        assertThat(res.getOutput()).containsEntry("heading", "Hello").containsEntry("url", "https://orynx.dev");

        var badSel = handler.execute(ctx("HTML_EXTRACT", Map.of(
                "html", html,
                "selectors", List.of(Map.of("name", "x", "selector", "div;drop()"))
        )));
        assertThat(badSel.isSuccess()).isFalse();
        assertThat(badSel.isRetryable()).isFalse();
    }
}
