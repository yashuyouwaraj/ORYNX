# OrynX DAG Dataflow Binding & Conditional Branching (Step 30)

## 1. Inter-Task Dataflow Expression Grammar
OrynX supports deterministic, bounded inter-task dataflow bindings with zero scripting, reflection, or arbitrary expression evaluation:

```text
{{tasks.<taskKey>.output.<segment>[<index>]...}}
```

- **Bounds**: Max expression length `256` chars, max path depth `8` segments, max array index `9999`, max `64` expressions per task, max resolved string `16,384` bytes, max task output `32,768` bytes.
- **Ancestor-Only Scope**: `<taskKey>` must be a direct or transitive upstream ancestor in the DAG (enforced in both `DagValidator` and `DagDataflowResolver`).
- **Type Preservation**: Standalone expressions preserve native JSON types (`Number`, `Boolean`, `String`, `Map`, `List`, `null`). Embedded string expressions allow scalar values only and fail closed on `null`, objects, or arrays.
- **Escaping**: `\{{` produces a literal `{{`.

## 2. HTTP_CALL Structured Output
`HTTP_CALL` preserves existing `statusCode` and raw string `body` outputs and additively exposes:
- `json`: Bounded JSON parse (max depth `8`) of the **already-redacted** response body when valid JSON object/array (omitted on non-JSON bodies).
- `headers`: Safe, redacted response headers (excluding `set-cookie`, `authorization`, `proxy-authenticate`, `www-authenticate`, `cookie`; max `32` headers / `4,096` bytes).

Downstream tasks access JSON fields explicitly via `{{tasks.<key>.output.json.<path>}}`.

## 3. Conditional Branching (`when`) & Join Policies (`joinPolicy`)
`when` and `joinPolicy` are dedicated optional fields on task definitions (separate from `config`).

- **Operators**: `EQ`, `NEQ`, `GT`, `GTE`, `LT`, `LTE`, `CONTAINS`, `IN`, `EXISTS`, `NOT_EXISTS` (strict typed comparisons, zero implicit coercion).
- **Combinators**: `all`, `any` (max nesting depth `3`, max `16` predicates).
- **Join Policies** (evaluated strictly after all direct predecessors settle):
  - `ALL_SUCCESS` *(default)*: Runs only when all predecessors `COMPLETED`; any `BRANCH_SKIPPED`/`DEPENDENCY_SKIPPED` predecessor yields `DEPENDENCY_SKIPPED` (workflow still succeeds); any `FAILED`/`DEPENDENCY_FAILED` predecessor yields `DEPENDENCY_FAILED` (workflow fails).
  - `ANY_SUCCESS`: Runs when at least one predecessor `COMPLETED` and zero predecessors `FAILED`/`DEPENDENCY_FAILED`; if all predecessors were branch/dependency-skipped, yields `DEPENDENCY_SKIPPED`.
  - *(Note: `ALL_SETTLED` is explicitly deferred.)*

## 4. `TRANSFORM` — `JSON_EXTRACT`
Extracts typed values from a JSON string, object, or array using the same bounded dot/bracket path syntax (`source`, `path`, optional `required` default `true`, optional `defaultValue`).

## 5. Secret-Taint & Second-Order Injection Protection
- `{{secret:...}}` placeholders are permitted **only** in `HTTP_CALL` headers and bodies (forbidden in URLs, `when` conditions, `TRANSFORM`, `ECHO`, `NOOP`, `SIMULATED`).
- `HttpCallTaskHandler` resolves `{{tasks.*}}` and `{{secret:*}}` in a **single non-recursive pass** via `DagDataflowResolver.resolveTemplateString`, ensuring upstream strings containing `{{secret:...}}` remain inert literals.
- Dynamically resolved URLs and headers pass through `SsrfProtectionValidator` and CRLF sanitization **after** dataflow resolution.
- Resolved secrets are redacted before JSON parsing and checkpoint persistence.

## 6. Atomic Skip Checkpoints & Recovery
`WorkflowTaskCheckpoint` persists `status = SKIPPED` and `skip_reason` (`BRANCH_SKIPPED`, `DEPENDENCY_SKIPPED`, or `DEPENDENCY_FAILED`) atomically under generation fencing. On `RECOVERY` and `RESUME`, `DagExecutionCoordinator` restores `SKIPPED` checkpoints without re-evaluating `when` or re-executing untaken branches.

## 7. Phase 3 Workflow-Building Node Contracts
- **`IF_ELSE`**: Evaluates typed `condition` via `DagConditionEvaluator`; outputs `{ result, branch: "true"|"false", selectedLabel, trueBranch, falseBranch }`.
- **`SWITCH`**: Evaluates `value` against ordered `cases: [{ name, equals }]` with `defaultBranch`; outputs `{ matched, branch, matchedCase, defaultBranch, input }`.
- **`MERGE`**: Deterministic upstream combination (`COMBINE_OBJECTS` with `LAST_WINS` or `PREFIX_TASK_KEY`, `COLLECT_ARRAY`, `FIRST_COMPLETED`); outputs `{ mode, sourceCount, sources, merged }`.
- **`LOOP`**: Bounded array iteration (`maxIterations` <= 1000) supporting `COLLECT`, `MAP_FIELDS`, `FILTER`, `REDUCE_SUM`, `REDUCE_COUNT`, optional `breakCondition`, and cooperative cancellation checks.
- **`WAIT`**: Computes `durationSeconds` (10..2,592,000) or ISO-8601 `resumeAt`, pauses via `timer_wait_<taskKey>` signal, and auto-resumes durably via `HumanWaitTimeoutScanner`.
- **`CALL_WORKFLOW`**: Invokes `/api/v1/internal/ownership/workflows/{targetWorkflowId}/call-workflow` with `X-Service-Auth`, deterministic `idempotencyKey`, and cycle/depth guards.
- **`DATA_MAP`**: Nested dot-path mapping with strict type validation/coercion (`STRING`, `NUMBER`, `BOOLEAN`, `ARRAY`, `OBJECT`, `ANY`), defaults, and required-field checks.
- **`CSV_PARSE`**: Bounded RFC-4180 parser (512 KB, <= 5000 rows, custom delimiter, quoted fields, escaped quotes, malformed-row reporting).
- **`HTML_EXTRACT`**: Bounded HTML extractor (512 KB, strips `<script>`/`<style>`, CSS selectors for `TEXT`/`ATTR`/`HTML`, single & repeated extraction).
