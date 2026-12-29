package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.ai.dto.AiWorkflowResponse;
import com.orynx.orchestrator.agent.AgentConflictException;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentService;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.dto.CreateAgentRequest;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.integration.planning.service.PlanningIntegrationService;
import com.orynx.orchestrator.memory.MemoryScope;
import com.orynx.orchestrator.memory.OrganizationalMemoryService;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Dynamic Multi-Agent Organization Engine.
 * Synthesizes mission-scoped departments, specialized agents, DAG task graphs,
 * loop-safe communication edges, quality gates, and HITL governance checkpoints.
 */
@Service
@Slf4j
public class MissionOrganizationService {

    public static final int DEFAULT_MAX_RETRIES = 2;
    public static final int MAX_ALLOWED_RETRIES = 5;
    public static final int DEFAULT_MAX_COMMUNICATION_HOPS = 6;
    private static final Pattern MISSION_ID_SAFE = Pattern.compile("[^a-zA-Z0-9._-]");
    private static final Pattern SECRET_REDACT_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+[A-Za-z0-9._\\-+/=]+|eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}|(?:api[_-]?key|password|secret|token)\\s*[:=]\\s*\\S+)"
    );
    private static final Pattern PEM_REDACT_PATTERN = Pattern.compile(
            "(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----"
    );

    private final AgentService agentService;
    private final AgentRepository agentRepository;
    private final OrganizationalMemoryService memoryService;
    private final WorkflowRepository workflowRepository;
    private final PlanningIntegrationService planningIntegrationService;
    private final WorkflowService workflowService;
    private final MissionLifecycleService missionLifecycleService;

    public MissionOrganizationService(
            AgentService agentService,
            AgentRepository agentRepository,
            OrganizationalMemoryService memoryService,
            WorkflowRepository workflowRepository
    ) {
        this(agentService, agentRepository, memoryService, workflowRepository, null, null, null);
    }

    public MissionOrganizationService(
            AgentService agentService,
            AgentRepository agentRepository,
            OrganizationalMemoryService memoryService,
            WorkflowRepository workflowRepository,
            PlanningIntegrationService planningIntegrationService,
            WorkflowService workflowService
    ) {
        this(agentService, agentRepository, memoryService, workflowRepository,
                planningIntegrationService, workflowService, null);
    }

    @Autowired
    public MissionOrganizationService(
            AgentService agentService,
            AgentRepository agentRepository,
            OrganizationalMemoryService memoryService,
            WorkflowRepository workflowRepository,
            @Autowired(required = false) PlanningIntegrationService planningIntegrationService,
            @Autowired(required = false) WorkflowService workflowService,
            @Autowired(required = false) MissionLifecycleService missionLifecycleService
    ) {
        this.agentService = agentService;
        this.agentRepository = agentRepository;
        this.memoryService = memoryService;
        this.workflowRepository = workflowRepository;
        this.planningIntegrationService = planningIntegrationService;
        this.workflowService = workflowService;
        this.missionLifecycleService = missionLifecycleService;
    }

    public MissionOrganizationPlan planOrganization(PlanMissionRequest request) {
        if (request == null || request.goal() == null || request.goal().isBlank()) {
            throw new AgentValidationException("Mission goal is required");
        }
        String goal = request.goal().trim();
        if (goal.length() > 4000) {
            throw new AgentValidationException("Mission goal exceeds maximum length of 4000 characters");
        }

        String missionId = sanitizeMissionId(request.missionId());
        String lower = goal.toLowerCase(Locale.ROOT);
        List<String> connectors = normalizeConnectors(request.requiredConnectors());
        int maxRetries = clampRetries(request.maxRetries());

        boolean needsResearch = containsAny(lower, "research", "investigate", "compare", "market", "benchmark", "source", "audit");
        boolean needsStrategy = containsAny(lower, "strategy", "roadmap", "plan", "architecture", "design", "prioritize", "launch");
        boolean needsEngineering = containsAny(lower, "code", "build", "implement", "deploy", "api", "bug", "pr", "github", "repo", "fix", "refactor")
                || connectors.contains("GITHUB");
        boolean needsData = containsAny(lower, "data", "excel", "sheet", "csv", "analytics", "metric", "report", "forecast", "sql", "onedrive")
                || connectors.contains("GOOGLE_SHEETS") || connectors.contains("MICROSOFT_ONEDRIVE") || connectors.contains("GOOGLE_DRIVE");
        boolean needsComms = containsAny(lower, "email", "gmail", "slack", "notify", "reply", "message", "announce", "customer", "triage", "support")
                || connectors.contains("GMAIL") || connectors.contains("SLACK");
        boolean needsOps = containsAny(lower, "deploy", "production", "prod", "delete", "migrate", "rollback", "incident", "schedule", "finance", "invoice", "payment", "refund");
        boolean needsSecurity = Boolean.TRUE.equals(request.includeSecurityReview())
                || containsAny(lower, "security", "auth", "oauth", "secret", "permission", "compliance", "vulnerability", "production", "prod", "delete", "payment", "finance");

        int specializedCount = (needsResearch ? 1 : 0) + (needsStrategy ? 1 : 0)
                + (needsEngineering ? 1 : 0) + (needsData ? 1 : 0)
                + (needsComms ? 1 : 0) + (needsOps ? 1 : 0) + (needsSecurity ? 1 : 0);

        String complexity = specializedCount <= 1 ? "SIMPLE" : (specializedCount <= 3 ? "STANDARD" : "COMPLEX");
        String memoryRef = "mission:" + missionId;

        Map<DepartmentType, Boolean> activeDepts = new LinkedHashMap<>();
        activeDepts.put(DepartmentType.OPERATIONS, true);
        if (needsResearch) activeDepts.put(DepartmentType.RESEARCH, true);
        if (needsStrategy || !"SIMPLE".equals(complexity)) activeDepts.put(DepartmentType.STRATEGY, true);
        if (needsEngineering) activeDepts.put(DepartmentType.ENGINEERING, true);
        if (needsData) activeDepts.put(DepartmentType.DATA_ANALYSIS, true);
        if (needsComms) activeDepts.put(DepartmentType.COMMUNICATIONS, true);
        if (needsSecurity) activeDepts.put(DepartmentType.SECURITY, true);
        activeDepts.put(DepartmentType.QUALITY_ASSURANCE, true);

        List<DepartmentType> departments = new ArrayList<>(activeDepts.keySet());
        List<AgentDefinition> agents = new ArrayList<>();
        List<MissionTaskNode> tasks = new ArrayList<>();
        List<CommunicationEdge> edges = new ArrayList<>();
        List<String> approvalCheckpoints = new ArrayList<>();

        // Always include lightweight Coordinator + Reviewer to enforce orchestration & quality gates.
        AgentDefinition coordinator = buildAgent(
                missionId, "coordinator", AgentRoleType.COORDINATOR, DepartmentType.OPERATIONS,
                "Mission Coordinator",
                "Coordinate mission execution, dependency resolution, and completion evaluation.",
                List.of("decompose_mission", "track_dependencies", "evaluate_completion"),
                List.of("workflow.orchestrate"),
                List.of("internal.dag"),
                memoryRef, maxRetries
        );
        agents.add(coordinator);

        tasks.add(new MissionTaskNode(
                "intake_plan", "Mission intake & scoping", DepartmentType.OPERATIONS,
                coordinator.agentKey(), List.of(), 0, false, null,
                List.of("scope_defined", "constraints_checked"), maxRetries, true, null
        ));

        List<String> wave1Tasks = new ArrayList<>();

        if (needsResearch) {
            AgentDefinition researcher = buildAgent(
                    missionId, "researcher", AgentRoleType.RESEARCHER, DepartmentType.RESEARCH,
                    "Research Agent",
                    "Gather and synthesize grounded evidence required for the mission.",
                    List.of("gather_sources", "synthesize_findings", "cite_evidence"),
                    List.of("knowledge.read"),
                    List.of("internal.memory", "web.search"),
                    memoryRef, maxRetries
            );
            agents.add(researcher);
            tasks.add(new MissionTaskNode(
                    "research_gather", "Research & evidence gathering", DepartmentType.RESEARCH,
                    researcher.agentKey(), List.of("intake_plan"), 1, false, null,
                    List.of("sources_cited", "summary_present"), maxRetries, true, coordinator.agentKey()
            ));
            edges.add(new CommunicationEdge(coordinator.agentKey(), researcher.agentKey(), "intake_plan", "research_gather", "TASK_DELEGATION", DEFAULT_MAX_COMMUNICATION_HOPS));
            wave1Tasks.add("research_gather");
        }

        if (needsData) {
            AgentDefinition analyst = buildAgent(
                    missionId, "analyst", AgentRoleType.ANALYST, DepartmentType.DATA_ANALYSIS,
                    "Data Analyst Agent",
                    "Extract, validate, and analyze structured data for the mission.",
                    List.of("extract_data", "compute_metrics", "validate_schema"),
                    List.of("data.analyze"),
                    connectors.stream().filter(c -> c.contains("SHEET") || c.contains("EXCEL") || c.contains("DRIVE") || c.contains("ONEDRIVE")).toList(),
                    memoryRef, maxRetries
            );
            agents.add(analyst);
            tasks.add(new MissionTaskNode(
                    "data_analysis", "Data extraction & analysis", DepartmentType.DATA_ANALYSIS,
                    analyst.agentKey(), List.of("intake_plan"), 1, false, null,
                    List.of("dataset_validated", "metrics_computed"), maxRetries, true, coordinator.agentKey()
            ));
            edges.add(new CommunicationEdge(coordinator.agentKey(), analyst.agentKey(), "intake_plan", "data_analysis", "TASK_DELEGATION", DEFAULT_MAX_COMMUNICATION_HOPS));
            wave1Tasks.add("data_analysis");
        }

        List<String> preExecDeps = wave1Tasks.isEmpty() ? List.of("intake_plan") : new ArrayList<>(wave1Tasks);

        if (needsStrategy || !"SIMPLE".equals(complexity)) {
            AgentDefinition planner = buildAgent(
                    missionId, "planner", AgentRoleType.PLANNER, DepartmentType.STRATEGY,
                    "Planner Agent",
                    "Translate research and data into an actionable, dependency-ordered execution plan.",
                    List.of("design_execution_plan", "identify_risks", "define_acceptance_criteria"),
                    List.of("mission.plan"),
                    List.of("internal.planner"),
                    memoryRef, maxRetries
            );
            agents.add(planner);
            int wave = wave1Tasks.isEmpty() ? 1 : 2;
            tasks.add(new MissionTaskNode(
                    "strategy_plan", "Execution strategy & risk plan", DepartmentType.STRATEGY,
                    planner.agentKey(), preExecDeps, wave, false, null,
                    List.of("plan_steps_defined", "risks_documented"), maxRetries, true, coordinator.agentKey()
            ));
            for (String dep : preExecDeps) {
                String from = findAgentForTask(tasks, dep, coordinator.agentKey());
                edges.add(new CommunicationEdge(from, planner.agentKey(), dep, "strategy_plan", "HANDOFF", DEFAULT_MAX_COMMUNICATION_HOPS));
            }
            preExecDeps = List.of("strategy_plan");
        }

        int execWave = nextWave(tasks, preExecDeps);
        List<String> postExecDeps = new ArrayList<>();

        if (needsEngineering) {
            ApprovalCategory approvalCat = containsAny(lower, "production", "prod", "deploy")
                    ? ApprovalCategory.PRODUCTION_DEPLOYMENT
                    : ApprovalCategory.GITHUB_MUTATION;
            boolean requiresApproval = connectors.contains("GITHUB") || containsAny(lower, "pr", "issue", "commit", "deploy", "production", "prod", "delete");
            AgentDefinition engineer = buildAgent(
                    missionId, "engineer", AgentRoleType.ENGINEER, DepartmentType.ENGINEERING,
                    "Engineering Agent",
                    "Implement technical changes, validate contracts, and prepare repository actions.",
                    List.of("design_patch", "implement_change", "run_checks"),
                    List.of("engineering.execute"),
                    connectors.contains("GITHUB") ? List.of("GITHUB") : List.of("internal.codegen"),
                    memoryRef, maxRetries
            );
            agents.add(engineer);
            tasks.add(new MissionTaskNode(
                    "engineering_execute", "Engineering implementation", DepartmentType.ENGINEERING,
                    engineer.agentKey(), preExecDeps, execWave, requiresApproval,
                    requiresApproval ? approvalCat : null,
                    List.of("artifact_produced", "checks_passed"), maxRetries, true, coordinator.agentKey()
            ));
            linkDeps(tasks, edges, preExecDeps, engineer.agentKey(), "engineering_execute");
            if (requiresApproval) {
                approvalCheckpoints.add("engineering_execute:" + approvalCat.name());
            }
            postExecDeps.add("engineering_execute");
        }

        if (needsComms) {
            List<String> commTools = connectors.stream().filter(c -> c.equals("GMAIL") || c.equals("SLACK")).toList();
            AgentDefinition executor = buildAgent(
                    missionId, "executor", AgentRoleType.EXECUTOR, DepartmentType.COMMUNICATIONS,
                    "Communications Executor Agent",
                    "Draft and dispatch approved external communications via configured connectors.",
                    List.of("draft_message", "prepare_payload", "dispatch_after_approval"),
                    List.of("connector.outbound"),
                    commTools.isEmpty() ? List.of("GMAIL", "SLACK") : commTools,
                    memoryRef, maxRetries
            );
            agents.add(executor);
            tasks.add(new MissionTaskNode(
                    "comms_dispatch", "External communication dispatch", DepartmentType.COMMUNICATIONS,
                    executor.agentKey(), preExecDeps, execWave, true, ApprovalCategory.EXTERNAL_COMMUNICATION,
                    List.of("recipient_verified", "content_approved"), maxRetries, true, coordinator.agentKey()
            ));
            linkDeps(tasks, edges, preExecDeps, executor.agentKey(), "comms_dispatch");
            approvalCheckpoints.add("comms_dispatch:" + ApprovalCategory.EXTERNAL_COMMUNICATION.name());
            postExecDeps.add("comms_dispatch");
        }

        if (connectors.contains("MICROSOFT_ONEDRIVE") || containsAny(lower, "excel write", "update excel", "upload onedrive", "modify file")) {
            String execKey = agents.stream().filter(a -> a.role() == AgentRoleType.EXECUTOR).map(AgentDefinition::agentKey).findFirst().orElse(null);
            if (execKey == null) {
                AgentDefinition executor = buildAgent(
                        missionId, "executor", AgentRoleType.EXECUTOR, DepartmentType.OPERATIONS,
                        "Operations Executor Agent",
                        "Execute approved Microsoft 365 file and workbook mutations.",
                        List.of("prepare_file_update", "dispatch_after_approval"),
                        List.of("connector.outbound"),
                        List.of("MICROSOFT_ONEDRIVE"),
                        memoryRef, maxRetries
                );
                agents.add(executor);
                execKey = executor.agentKey();
            }
            tasks.add(new MissionTaskNode(
                    "microsoft_file_mutation", "OneDrive/Excel mutation", DepartmentType.OPERATIONS,
                    execKey, preExecDeps, execWave, true, ApprovalCategory.MICROSOFT_FILE_MUTATION,
                    List.of("target_path_verified", "payload_approved"), maxRetries, true, coordinator.agentKey()
            ));
            linkDeps(tasks, edges, preExecDeps, execKey, "microsoft_file_mutation");
            approvalCheckpoints.add("microsoft_file_mutation:" + ApprovalCategory.MICROSOFT_FILE_MUTATION.name());
            postExecDeps.add("microsoft_file_mutation");
        }

        if (postExecDeps.isEmpty()) {
            ApprovalCategory opApproval = detectSensitiveCategory(lower);
            AgentDefinition executor = buildAgent(
                    missionId, "executor", AgentRoleType.EXECUTOR, DepartmentType.OPERATIONS,
                    "Executor Agent",
                    "Execute the primary mission action within configured governance constraints.",
                    List.of("execute_task", "report_result"),
                    List.of("task.execute"),
                    connectors.isEmpty() ? List.of("internal.executor") : connectors,
                    memoryRef, maxRetries
            );
            agents.add(executor);
            tasks.add(new MissionTaskNode(
                    "mission_execute", "Primary mission execution", DepartmentType.OPERATIONS,
                    executor.agentKey(), preExecDeps, execWave, opApproval != null, opApproval,
                    List.of("result_present", "errors_absent"), maxRetries, true, coordinator.agentKey()
            ));
            linkDeps(tasks, edges, preExecDeps, executor.agentKey(), "mission_execute");
            if (opApproval != null) {
                approvalCheckpoints.add("mission_execute:" + opApproval.name());
            }
            postExecDeps.add("mission_execute");
        }

        if (needsSecurity) {
            AgentDefinition security = buildAgent(
                    missionId, "security", AgentRoleType.SECURITY, DepartmentType.SECURITY,
                    "Security Agent",
                    "Audit actions for secret leakage, tenant isolation, and least-privilege compliance.",
                    List.of("check_secret_redaction", "verify_tenant_isolation", "verify_approval_binding"),
                    List.of("security.audit"),
                    List.of("internal.security"),
                    memoryRef, maxRetries
            );
            agents.add(security);
            int secWave = nextWave(tasks, postExecDeps);
            tasks.add(new MissionTaskNode(
                    "security_review", "Security & governance audit", DepartmentType.SECURITY,
                    security.agentKey(), new ArrayList<>(postExecDeps), secWave, false, null,
                    List.of("no_secret_leakage", "tenant_isolated", "approvals_bound"), maxRetries, true, null
            ));
            linkDeps(tasks, edges, postExecDeps, security.agentKey(), "security_review");
            postExecDeps = List.of("security_review");
        }

        AgentDefinition reviewer = buildAgent(
                missionId, "reviewer", AgentRoleType.REVIEWER, DepartmentType.QUALITY_ASSURANCE,
                "Reviewer Agent",
                "Independently validate task outputs against acceptance criteria before mission completion.",
                List.of("validate_outputs", "check_acceptance_criteria", "escalate_failures"),
                List.of("quality.review"),
                List.of("internal.qa"),
                memoryRef, maxRetries
        );
        agents.add(reviewer);
        int reviewWave = nextWave(tasks, postExecDeps);
        tasks.add(new MissionTaskNode(
                "quality_review", "Independent quality & completion review", DepartmentType.QUALITY_ASSURANCE,
                reviewer.agentKey(), new ArrayList<>(postExecDeps), reviewWave, false, null,
                List.of("all_criteria_satisfied", "no_unresolved_failures"), maxRetries, true, null
        ));
        linkDeps(tasks, edges, postExecDeps, reviewer.agentKey(), "quality_review");

        int parallelWaves = tasks.stream().mapToInt(MissionTaskNode::wave).max().orElse(0) + 1;
        List<String> completionCriteria = new ArrayList<>();
        completionCriteria.add("All DAG tasks completed and validated by Reviewer Agent");
        completionCriteria.add("Zero secret values exposed in agent context or outputs");
        if (!approvalCheckpoints.isEmpty()) {
            completionCriteria.add("All sensitive action approvals granted by human operator with matching action hash");
        }

        Map<String, Object> observability = new LinkedHashMap<>();
        observability.put("missionId", missionId);
        observability.put("departmentCount", departments.size());
        observability.put("agentCount", agents.size());
        observability.put("taskCount", tasks.size());
        observability.put("parallelWaves", parallelWaves);
        observability.put("approvalCheckpointCount", approvalCheckpoints.size());
        observability.put("tokenUsageTracked", true);
        observability.put("executionEngine", "EXISTING_DAG_ENGINE");
        observability.put("plannerSource", "DETERMINISTIC");

        if (Boolean.TRUE.equals(request.useAiPlanner()) && planningIntegrationService != null) {
            String redactedGoal = redactSecretsForModel(goal);
            try {
                AiWorkflowResponse aiPlan = planningIntegrationService.generateWorkflowPlan(redactedGoal);
                if (isValidAiPlan(aiPlan)) {
                    observability.put("plannerSource", "AI_PLANNER");
                    observability.put("aiSuggestedWorkflowName", aiPlan.getWorkflowName().trim());
                    observability.put("aiSuggestedTasks", aiPlan.getTasks().stream()
                            .filter(Objects::nonNull)
                            .map(String::trim)
                            .filter(s -> !s.isBlank())
                            .limit(8)
                            .toList());
                } else {
                    observability.put("plannerSource", "DETERMINISTIC_FALLBACK");
                    observability.put("aiFallbackReason", "AI planner returned empty, malformed, or emergency plan");
                }
            } catch (Exception ex) {
                log.warn("AI mission planner unavailable, falling back safely: {}", ex.getMessage());
                observability.put("plannerSource", "DETERMINISTIC_FALLBACK");
                observability.put("aiFallbackReason", "AI planner invocation failed");
            }
        }

        MissionOrganizationPlan plan = new MissionOrganizationPlan(
                missionId, goal, complexity, departments, agents, tasks, edges,
                approvalCheckpoints, completionCriteria, parallelWaves,
                DEFAULT_MAX_COMMUNICATION_HOPS, observability
        );
        validatePlanDag(plan);
        return plan;
    }

    public String redactSecretsForModel(String input) {
        if (input == null) {
            return "";
        }
        String scrubbed = PEM_REDACT_PATTERN.matcher(input).replaceAll("[REDACTED_PRIVATE_KEY]");
        return SECRET_REDACT_PATTERN.matcher(scrubbed).replaceAll("[REDACTED]");
    }

    private boolean isValidAiPlan(AiWorkflowResponse aiPlan) {
        if (aiPlan == null || aiPlan.getWorkflowName() == null || aiPlan.getWorkflowName().isBlank()) {
            return false;
        }
        if ("Emergency Workflow Plan".equalsIgnoreCase(aiPlan.getWorkflowName().trim())) {
            return false;
        }
        if (aiPlan.getTasks() == null || aiPlan.getTasks().isEmpty()) {
            return false;
        }
        long validTasks = aiPlan.getTasks().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isBlank() && s.length() <= 200)
                .count();
        return validTasks >= 2;
    }

    /**
     * Validates task uniqueness, dependency existence, self-dependency prohibition,
     * and acyclicity using Kahn's topological sort.
     */
    public void validatePlanDag(MissionOrganizationPlan plan) {
        if (plan == null || plan.tasks() == null || plan.tasks().isEmpty()) {
            throw new AgentValidationException("Mission plan must contain at least one task");
        }
        Set<String> validAgentKeys = new HashSet<>();
        if (plan.agents() != null) {
            for (AgentDefinition a : plan.agents()) {
                if (a.agentKey() != null && !a.agentKey().isBlank()) {
                    validAgentKeys.add(a.agentKey());
                }
            }
        }
        Map<String, List<String>> depsByTask = new LinkedHashMap<>();
        for (MissionTaskNode task : plan.tasks()) {
            if (task.taskKey() == null || task.taskKey().isBlank()) {
                throw new AgentValidationException("Task key is required");
            }
            if (depsByTask.containsKey(task.taskKey())) {
                throw new AgentValidationException("Duplicate taskKey in mission plan: " + task.taskKey());
            }
            if (!validAgentKeys.isEmpty() && (task.assignedAgentKey() == null || !validAgentKeys.contains(task.assignedAgentKey()))) {
                throw new AgentValidationException("Invalid assignedAgentKey '" + task.assignedAgentKey() + "' on task '" + task.taskKey() + "'");
            }
            if (task.maxRetries() < 0 || task.maxRetries() > MAX_ALLOWED_RETRIES) {
                throw new AgentValidationException("Invalid maxRetries " + task.maxRetries() + " on task '" + task.taskKey() + "'");
            }
            if ((task.requiresApproval() || task.department() == DepartmentType.QUALITY_ASSURANCE)
                    && (task.acceptanceCriteria() == null || task.acceptanceCriteria().isEmpty())) {
                throw new AgentValidationException("Missing acceptanceCriteria on validated task '" + task.taskKey() + "'");
            }
            depsByTask.put(task.taskKey(), task.dependsOn() == null ? List.of() : task.dependsOn());
        }

        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();
        for (String key : depsByTask.keySet()) {
            inDegree.put(key, 0);
            dependents.put(key, new ArrayList<>());
        }
        for (Map.Entry<String, List<String>> e : depsByTask.entrySet()) {
            String taskKey = e.getKey();
            for (String dep : e.getValue()) {
                if (taskKey.equals(dep)) {
                    throw new AgentValidationException("Self-dependency detected on task: " + taskKey);
                }
                if (!depsByTask.containsKey(dep)) {
                    throw new AgentValidationException("Missing dependency '" + dep + "' referenced by task '" + taskKey + "'");
                }
                inDegree.put(taskKey, inDegree.get(taskKey) + 1);
                dependents.get(dep).add(taskKey);
            }
        }

        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) queue.add(e.getKey());
        }
        int visited = 0;
        while (!queue.isEmpty()) {
            String current = queue.poll();
            visited++;
            for (String next : dependents.get(current)) {
                int updated = inDegree.get(next) - 1;
                inDegree.put(next, updated);
                if (updated == 0) queue.add(next);
            }
        }
        if (visited != depsByTask.size()) {
            throw new AgentValidationException("Mission plan DAG contains a cycle");
        }
    }

    /**
     * Bridges a validated mission plan into a real executable Workflow + WorkflowTasks
     * in the existing DAG engine while provisioning required agents idempotently.
     */
    @Transactional
    public MaterializeMissionResponse materializeWorkflow(Long userId, ProvisionMissionOrgRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid userId is required to materialize a mission workflow");
        }
        if (request == null || request.plan() == null) {
            throw new AgentValidationException("Mission organization plan is required");
        }
        if (workflowService == null) {
            throw new IllegalStateException("WorkflowService is not configured");
        }
        MissionOrganizationPlan plan = request.plan();
        validatePlanDag(plan);

        // Provision agents first without workflowId so AgentRegistry entries exist before task binding
        ProvisionMissionOrgResponse provisioned = provisionOrganization(userId, new ProvisionMissionOrgRequest(plan, null));

        String suggestedName = plan.observability() != null && plan.observability().get("aiSuggestedWorkflowName") instanceof String s && !s.isBlank()
                ? s.trim()
                : "Mission: " + plan.missionId();
        String plannerSource = plan.observability() != null && plan.observability().get("plannerSource") instanceof String s
                ? s
                : "DETERMINISTIC";

        List<CreateWorkflowTaskRequest> wfTasks = new ArrayList<>();
        int order = 1;
        for (MissionTaskNode t : plan.tasks()) {
            Map<String, Object> config = new LinkedHashMap<>();
            String taskType;
            if (t.requiresApproval()) {
                // Strictly use DagValidator.ALLOWED_HUMAN_WAIT_CONFIG_KEYS so real HITL wait pauses execution
                taskType = "HUMAN_WAIT";
                config.put("waitType", "APPROVAL");
                config.put("prompt", "Approve " + t.name()
                        + (t.approvalCategory() != null ? " (" + t.approvalCategory().name() + ")" : ""));
                config.put("timeoutSeconds", 300);
            } else {
                // Routes autonomous mission tasks to real AgentExecutionTaskHandler in execution-service.
                taskType = "AGENT_EXECUTION";
                config.put("missionId", plan.missionId());
                config.put("department", t.department().name());
                config.put("requiresApproval", false);
                config.put("acceptanceCriteria", t.acceptanceCriteria());
                config.put("executionMode", "AUTONOMOUS_AGENT_MODEL");
                config.put("prompt", t.name() + " for mission: " + plan.goal());
                if (plan.agents() != null) {
                    plan.agents().stream()
                            .filter(a -> a.agentKey().equals(t.assignedAgentKey()))
                            .findFirst()
                            .ifPresent(a -> config.put("requiredCapabilities", a.capabilityRequirements()));
                }
            }

            wfTasks.add(CreateWorkflowTaskRequest.builder()
                    .taskKey(t.taskKey())
                    .name(t.name())
                    .taskType(taskType)
                    .dependsOn(t.dependsOn())
                    .agentKey(t.assignedAgentKey())
                    .maxRetries(t.maxRetries())
                    .timeoutMs(120_000L)
                    .executionOrder(order++)
                    .priority(t.requiresApproval() ? "HIGH" : "NORMAL")
                    .config(config)
                    .build());
        }

        CreateWorkflowRequest createReq = new CreateWorkflowRequest();
        createReq.setName(suggestedName.length() > 120 ? suggestedName.substring(0, 120) : suggestedName);
        createReq.setGoal(plan.goal());
        createReq.setOrgKey(request.orgKey());
        createReq.setTasks(wfTasks);

        Workflow createdWorkflow = workflowService.createWorkflow(createReq, userId);

        // Link mission context directly into the workflow-scoped memory within the same transaction
        // so the newly created (uncommitted) workflow is visible to ownership validation.
        memoryService.upsertForUserInTx(userId, UpsertMemoryRequest.builder()
                .scope(MemoryScope.WORKFLOW)
                .scopeKey(String.valueOf(createdWorkflow.getId()))
                .memoryKey("mission-org-" + sanitizeMissionId(plan.missionId()))
                .value(Map.of(
                        "missionId", plan.missionId(),
                        "workflowId", createdWorkflow.getId(),
                        "plannerSource", plannerSource,
                        "approvalCheckpoints", plan.approvalCheckpoints(),
                        "completionCriteria", plan.completionCriteria()
                ))
                .tags(List.of("mission-org", "materialized"))
                .ttlSeconds(86_400L * 30L)
                .build());

        if (missionLifecycleService != null) {
            missionLifecycleService.registerPlannedMission(
                    userId, plan, createdWorkflow.getId(), null, createdWorkflow.getOrgRefId());
        }

        return new MaterializeMissionResponse(
                plan.missionId(),
                createdWorkflow.getId(),
                createdWorkflow.getName(),
                provisioned.createdAgentKeys(),
                provisioned.reusedAgentKeys(),
                String.valueOf(createdWorkflow.getId()),
                wfTasks.size(),
                plan.approvalCheckpoints().size(),
                plannerSource,
                createdWorkflow.getOrgRefId()
        );
    }

    @Transactional
    public ProvisionMissionOrgResponse provisionOrganization(Long userId, ProvisionMissionOrgRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid userId is required to provision a mission organization");
        }
        if (request == null || request.plan() == null) {
            throw new AgentValidationException("Mission organization plan is required");
        }
        MissionOrganizationPlan plan = request.plan();
        String missionId = sanitizeMissionId(plan.missionId());

        if (request.workflowId() != null && workflowRepository.findByIdAndUserId(request.workflowId(), userId).isEmpty()) {
            throw new WorkflowNotFoundException("Workflow not found or not owned by user: " + request.workflowId());
        }

        List<String> created = new ArrayList<>();
        List<String> reused = new ArrayList<>();

        for (AgentDefinition def : plan.agents()) {
            if (agentRepository.existsByUserIdAndAgentKey(userId, def.agentKey())) {
                reused.add(def.agentKey());
                continue;
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("missionId", missionId);
            metadata.put("department", def.department().name());
            metadata.put("objective", def.objective());
            metadata.put("responsibilities", def.responsibilities());
            metadata.put("memoryScopeRef", def.memoryScopeRef());
            metadata.put("maxRetries", def.executionConstraints().getOrDefault("maxRetries", DEFAULT_MAX_RETRIES));

            CreateAgentRequest createReq = CreateAgentRequest.builder()
                    .agentKey(def.agentKey())
                    .displayName(def.displayName())
                    .role(def.role().name())
                    .allowedCapabilities(def.capabilityRequirements())
                    .metadata(metadata)
                    .build();
            try {
                agentService.createAgentForUser(createReq, userId);
                created.add(def.agentKey());
            } catch (AgentConflictException ex) {
                reused.add(def.agentKey());
            }
        }

        String memoryScopeKey = request.workflowId() != null ? String.valueOf(request.workflowId()) : "org-missions";
        MemoryScope scope = request.workflowId() != null ? MemoryScope.WORKFLOW : MemoryScope.ORG;
        Map<String, Object> contextValue = new LinkedHashMap<>();
        contextValue.put("missionId", missionId);
        contextValue.put("complexity", plan.complexity());
        contextValue.put("departments", plan.departments().stream().map(Enum::name).toList());
        contextValue.put("agentKeys", plan.agents().stream().map(AgentDefinition::agentKey).toList());
        contextValue.put("approvalCheckpoints", plan.approvalCheckpoints());
        contextValue.put("completionCriteria", plan.completionCriteria());

        memoryService.upsertForUser(userId, UpsertMemoryRequest.builder()
                .scope(scope)
                .scopeKey(memoryScopeKey)
                .memoryKey("mission-org-" + missionId)
                .value(contextValue)
                .tags(List.of("mission-org", plan.complexity().toLowerCase(Locale.ROOT)))
                .ttlSeconds(86_400L * 30L)
                .build());

        log.info("Provisioned mission org: userId={}, missionId={}, created={}, reused={}",
                userId, missionId, created.size(), reused.size());

        return new ProvisionMissionOrgResponse(
                missionId, created, reused, memoryScopeKey,
                plan.tasks().size(), plan.approvalCheckpoints().size()
        );
    }

    public ValidateAgentOutputResponse validateAgentOutput(ValidateAgentOutputRequest request) {
        if (request == null || request.taskKey() == null || request.taskKey().isBlank()) {
            throw new AgentValidationException("taskKey is required");
        }
        List<String> criteria = request.acceptanceCriteria() == null ? List.of() : request.acceptanceCriteria();
        Map<String, Object> output = request.output() == null ? Map.of() : request.output();
        List<String> failed = new ArrayList<>();

        for (String c : criteria) {
            Object val = output.get(c);
            if (val == null || Boolean.FALSE.equals(val) || (val instanceof String s && s.isBlank())) {
                failed.add(c);
            }
        }

        if (output.isEmpty() && request.selfClaimedSuccess()) {
            failed.add("output_payload_missing");
        }

        if (failed.isEmpty()) {
            return new ValidateAgentOutputResponse(
                    true, "APPROVED", List.of(), false, false, null,
                    "All acceptance criteria satisfied"
            );
        }

        int maxRetries = Math.max(0, Math.min(request.maxRetries(), MAX_ALLOWED_RETRIES));
        boolean canRetry = request.attemptCount() < maxRetries;
        if (canRetry) {
            return new ValidateAgentOutputResponse(
                    false, "RETRY", failed, true, false, null,
                    "Self-claimed completion rejected; missing criteria: " + String.join(", ", failed)
            );
        }
        return new ValidateAgentOutputResponse(
                false, "ESCALATE_HUMAN", failed, false, true, request.fallbackAgentKey(),
                "Bounded retries exhausted; escalated to human review. Missing: " + String.join(", ", failed)
        );
    }

    public boolean validateGovernanceApproval(
            String actorAgentKey,
            ApprovalCategory category,
            boolean humanApproved,
            boolean actionHashMatches
    ) {
        if (category == null) {
            return true;
        }
        // Agents can NEVER approve their own sensitive actions.
        if (!humanApproved) {
            log.warn("Blocked unapproved sensitive action: actor={}, category={}", actorAgentKey, category);
            return false;
        }
        if (!actionHashMatches) {
            log.warn("Blocked sensitive action with mismatched approval hash: actor={}, category={}", actorAgentKey, category);
            return false;
        }
        return true;
    }

    public CommunicationGuardResult evaluateCommunicationHop(
            Set<String> seenEdgeKeys,
            String fromAgentKey,
            String toAgentKey,
            String targetTaskKey,
            int currentHop,
            int maxHops
    ) {
        int limit = maxHops > 0 ? maxHops : DEFAULT_MAX_COMMUNICATION_HOPS;
        if (fromAgentKey != null && fromAgentKey.equals(toAgentKey)) {
            return new CommunicationGuardResult(false, "Self-messaging loop blocked", currentHop, limit);
        }
        if (currentHop >= limit) {
            return new CommunicationGuardResult(false, "Maximum communication hop limit reached", currentHop, limit);
        }
        String edgeKey = fromAgentKey + "->" + toAgentKey + ":" + targetTaskKey;
        if (seenEdgeKeys != null && seenEdgeKeys.contains(edgeKey)) {
            return new CommunicationGuardResult(false, "Duplicate handoff edge blocked (loop prevention)", currentHop, limit);
        }
        return new CommunicationGuardResult(true, "Allowed", currentHop + 1, limit);
    }

    public MissionCompletionResult evaluateMissionCompletion(
            List<MissionTaskNode> tasks,
            Map<String, String> taskStatuses,
            Set<String> approvedTaskKeys
    ) {
        List<String> incomplete = new ArrayList<>();
        List<String> pendingApprovals = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        for (MissionTaskNode task : tasks) {
            String status = taskStatuses.getOrDefault(task.taskKey(), "PENDING").toUpperCase(Locale.ROOT);
            if ("FAILED".equals(status) || "REJECTED".equals(status)) {
                failed.add(task.taskKey());
            } else if (!"COMPLETED".equals(status)) {
                incomplete.add(task.taskKey());
            }
            if (task.requiresApproval() && (approvedTaskKeys == null || !approvedTaskKeys.contains(task.taskKey()))) {
                pendingApprovals.add(task.taskKey());
            }
        }

        if (!failed.isEmpty()) {
            return new MissionCompletionResult(false, "FAILED", incomplete, pendingApprovals, failed);
        }
        if (!pendingApprovals.isEmpty()) {
            return new MissionCompletionResult(false, "AWAITING_APPROVAL", incomplete, pendingApprovals, failed);
        }
        if (!incomplete.isEmpty()) {
            return new MissionCompletionResult(false, "IN_PROGRESS", incomplete, pendingApprovals, failed);
        }
        return new MissionCompletionResult(true, "COMPLETED", List.of(), List.of(), List.of());
    }

    private AgentDefinition buildAgent(
            String missionId,
            String roleSlug,
            AgentRoleType role,
            DepartmentType department,
            String displayName,
            String objective,
            List<String> responsibilities,
            List<String> capabilities,
            List<String> tools,
            String memoryRef,
            int maxRetries
    ) {
        String key = truncateKey(missionId + "-" + roleSlug, 64);
        return new AgentDefinition(
                key,
                role,
                department,
                displayName,
                objective,
                responsibilities,
                capabilities,
                tools,
                Map.of("type", "object", "required", List.of("missionId", "contextRef")),
                Map.of("type", "object", "required", List.of("status", "summary", "artifacts")),
                Map.of("maxRetries", maxRetries, "canSelfApprove", false, "tenantIsolated", true, "secretRedaction", true),
                Map.of("provider", "nvidia", "model", "meta/llama-3.1-8b-instruct", "temperature", 0.2),
                memoryRef,
                "READY"
        );
    }

    private static ApprovalCategory detectSensitiveCategory(String lower) {
        if (containsAny(lower, "payment", "invoice", "refund", "finance", "financial")) return ApprovalCategory.FINANCIAL_OPERATION;
        if (containsAny(lower, "production", "prod", "deploy")) return ApprovalCategory.PRODUCTION_DEPLOYMENT;
        if (containsAny(lower, "delete", "drop", "destroy", "wipe", "purge")) return ApprovalCategory.DESTRUCTIVE_OPERATION;
        if (containsAny(lower, "email", "gmail", "slack", "notify", "reply")) return ApprovalCategory.EXTERNAL_COMMUNICATION;
        if (containsAny(lower, "github", "pull request", "merge", "issue")) return ApprovalCategory.GITHUB_MUTATION;
        if (containsAny(lower, "onedrive", "excel", "workbook")) return ApprovalCategory.MICROSOFT_FILE_MUTATION;
        return null;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private static List<String> normalizeConnectors(List<String> connectors) {
        if (connectors == null) return List.of();
        return connectors.stream()
                .filter(Objects::nonNull)
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .filter(s -> !s.isBlank())
                .distinct()
                .toList();
    }

    private static int clampRetries(Integer raw) {
        if (raw == null) return DEFAULT_MAX_RETRIES;
        return Math.max(0, Math.min(raw, MAX_ALLOWED_RETRIES));
    }

    private static String sanitizeMissionId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "m-" + Long.toString(System.currentTimeMillis(), 36);
        }
        String cleaned = MISSION_ID_SAFE.matcher(raw.trim().toLowerCase(Locale.ROOT)).replaceAll("-");
        return truncateKey(cleaned, 36);
    }

    private static String truncateKey(String s, int maxLen) {
        String trimmed = s.replaceAll("-{2,}", "-").replaceAll("^-|-$", "");
        if (trimmed.length() < 2) trimmed = "mission-" + trimmed;
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen).replaceAll("-$", "");
    }

    private static int nextWave(List<MissionTaskNode> tasks, List<String> deps) {
        int maxDep = -1;
        for (String dep : deps) {
            for (MissionTaskNode t : tasks) {
                if (t.taskKey().equals(dep)) {
                    maxDep = Math.max(maxDep, t.wave());
                }
            }
        }
        return maxDep + 1;
    }

    private static String findAgentForTask(List<MissionTaskNode> tasks, String taskKey, String fallback) {
        return tasks.stream()
                .filter(t -> t.taskKey().equals(taskKey))
                .map(MissionTaskNode::assignedAgentKey)
                .findFirst()
                .orElse(fallback);
    }

    private static void linkDeps(
            List<MissionTaskNode> tasks,
            List<CommunicationEdge> edges,
            List<String> deps,
            String targetAgentKey,
            String targetTaskKey
    ) {
        for (String dep : deps) {
            String from = findAgentForTask(tasks, dep, targetAgentKey);
            if (!from.equals(targetAgentKey)) {
                edges.add(new CommunicationEdge(from, targetAgentKey, dep, targetTaskKey, "HANDOFF", DEFAULT_MAX_COMMUNICATION_HOPS));
            }
        }
    }
}
