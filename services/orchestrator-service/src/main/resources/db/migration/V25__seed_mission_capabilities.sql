-- Phase 9C: Seed core mission organization capability keys so MissionOrganizationService.materializeWorkflow
-- succeeds cleanly on fresh and existing PostgreSQL installations without manual admin bootstrap.
-- Additive and idempotent (ON CONFLICT DO NOTHING).

INSERT INTO capabilities (
    capability_key,
    version,
    display_name,
    description,
    category,
    execution_type,
    status,
    created_at,
    updated_at
)
VALUES
    ('workflow.orchestrate', '1.0.0', 'Workflow Orchestration', 'Coordinate multi-agent mission DAGs and lifecycle transitions.', 'ORCHESTRATION', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('knowledge.read', '1.0.0', 'Knowledge Read', 'Read organizational memory and mission context.', 'RESEARCH', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('data.analyze', '1.0.0', 'Data Analysis', 'Analyze metrics, telemetry, and structured datasets.', 'DATA_ANALYSIS', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('mission.plan', '1.0.0', 'Mission Planning', 'Decompose mission objectives into governed task graphs.', 'PLANNING', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('engineering.execute', '1.0.0', 'Engineering Execution', 'Propose and execute engineering tasks within mission scope.', 'ENGINEERING', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('connector.outbound', '1.0.0', 'Connector Outbound', 'Invoke governed outbound connector actions subject to HITL approval.', 'COMMUNICATIONS', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('task.execute', '1.0.0', 'Task Execution', 'Execute operational workflow tasks within authorized scope.', 'OPERATIONS', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('security.audit', '1.0.0', 'Security Audit', 'Perform security review and policy compliance checks.', 'SECURITY', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint),
    ('quality.review', '1.0.0', 'Quality Review', 'Perform independent peer review and acceptance validation.', 'QUALITY_ASSURANCE', 'AGENT_EXECUTION', 'ACTIVE', (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint, (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint)
ON CONFLICT (capability_key, version) DO NOTHING;
