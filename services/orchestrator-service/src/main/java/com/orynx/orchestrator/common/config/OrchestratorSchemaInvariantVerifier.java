package com.orynx.orchestrator.common.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 32: Read-only PostgreSQL catalog invariant verifier for orchestrator-service.
 * Runs after Flyway and Hibernate ddl-auto=validate to enforce invariants Hibernate
 * cannot validate: unique constraints, check constraints, foreign keys, NOT NULL,
 * identity generation, and query-critical index column definitions.
 */
@Component
@ConditionalOnProperty(name = "orynx.schema.verify-invariants", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class OrchestratorSchemaInvariantVerifier implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        verify();
    }

    public void verify() {
        if (!isPostgreSql()) {
            log.debug("Skipping PostgreSQL schema invariant verification on non-PostgreSQL datasource");
            return;
        }
        List<String> violations = new ArrayList<>();

        // 1. Identity / default PKs
        for (String table : List.of("workflows", "workflow_tasks", "workflow_task_dependencies",
                "workflow_executions", "execution_events", "user_secrets",
                "orchestrator_outbox_events", "orchestrator_outbox_replay_audit",
                "workflow_versions", "workflow_schedules", "schedule_executions",
                "capabilities", "webhook_triggers", "webhook_deliveries", "human_waits",
                "agents", "agent_messages", "organizational_memory_entries",
                "form_triggers", "form_submissions", "workflow_chain_dispatches",
                "connector_connections", "connector_subscriptions", "connector_deliveries",
                "missions", "mission_plan_versions", "mission_approvals", "mission_audit_events",
                "enterprise_organizations", "enterprise_workspaces", "enterprise_memberships",
                "enterprise_policies", "enterprise_usage_records", "enterprise_audit_events",
                "mission_artifacts", "capability_skills", "plugins",
                "plugin_installations", "plugin_audit_events",
                "mission_debates", "mission_reflections", "agent_evolution_metrics",
                "continuous_missions", "billing_subscriptions", "billing_webhook_events",
                "user_notifications", "self_dev_proposals")) {
            verifyIdentityOrDefault(table, "id", violations);
        }

        // 2. Unique constraints (column-normalized via pg_constraint + pg_attribute)
        verifyUniqueConstraint("user_secrets", "uk_user_secrets_user_key", List.of("user_id", "secret_key"), violations);
        verifyUniqueConstraint("workflow_task_dependencies", "uk_wf_task_dep",
                List.of("workflow_id", "task_key", "depends_on_task_key"), violations);
        verifyUniqueConstraint("orchestrator_outbox_events", "uk_orch_outbox_event_id",
                List.of("event_id"), violations);
        verifyUniqueConstraint("workflow_versions", "uk_wf_versions_wf_num",
                List.of("workflow_id", "version_number"), violations);
        verifyUniqueConstraint("schedule_executions", "uk_sched_exec_logical_key",
                List.of("logical_dispatch_key"), violations);
        verifyUniqueConstraint("workflow_execution_tasks", "uk_wf_exec_tasks_exec_key",
                List.of("execution_id", "task_key"), violations);
        verifyUniqueConstraint("capabilities", "uk_capability_key_version",
                List.of("capability_key", "version"), violations);
        verifyUniqueConstraint("webhook_triggers", "uk_webhook_triggers_key",
                List.of("trigger_key"), violations);
        verifyUniqueConstraint("webhook_deliveries", "uk_webhook_delivery_idemp",
                List.of("trigger_id", "delivery_id"), violations);
        verifyUniqueConstraint("agents", "uk_agents_user_key",
                List.of("user_id", "agent_key"), violations);
        verifyUniqueConstraint("agent_messages", "uk_agent_messages_idempotency",
                List.of("idempotency_key"), violations);
        verifyUniqueConstraint("organizational_memory_entries", "uk_org_memory_user_scope_key",
                List.of("user_id", "scope", "scope_key", "memory_key"), violations);
        verifyUniqueConstraint("form_triggers", "uk_form_triggers_key",
                List.of("form_key"), violations);
        verifyUniqueConstraint("form_submissions", "uk_form_submissions_idemp",
                List.of("form_trigger_id", "submission_key"), violations);
        verifyUniqueConstraint("workflow_chain_dispatches", "uk_wf_chain_dispatch_parent_child",
                List.of("parent_execution_id", "child_workflow_id"), violations);
        verifyUniqueConstraint("workflow_chain_dispatches", "uk_wf_chain_dispatch_idem_key",
                List.of("idempotency_key"), violations);
        verifyUniqueConstraint("connector_connections", "uk_connector_conn_user_prov_ext",
                List.of("user_id", "provider", "external_account_id"), violations);
        verifyUniqueConstraint("connector_subscriptions", "uk_connector_sub_key",
                List.of("subscription_key"), violations);
        verifyUniqueConstraint("connector_deliveries", "uk_connector_delivery_idemp",
                List.of("subscription_id", "external_event_id"), violations);
        verifyUniqueConstraint("missions", "uk_missions_mission_id",
                List.of("mission_id"), violations);
        verifyUniqueConstraint("mission_plan_versions", "uk_mission_plan_ver_num",
                List.of("mission_ref_id", "version_number"), violations);
        verifyUniqueConstraint("mission_approvals", "uk_mission_approvals_aid",
                List.of("approval_id"), violations);
        verifyUniqueConstraint("mission_audit_events", "uk_mission_audit_event_id",
                List.of("event_id"), violations);
        verifyUniqueConstraint("enterprise_organizations", "uk_ent_org_key",
                List.of("org_key"), violations);
        verifyUniqueConstraint("enterprise_workspaces", "uk_ent_ws_org_key",
                List.of("org_ref_id", "workspace_key"), violations);
        verifyUniqueConstraint("enterprise_memberships", "uk_ent_member_org_user",
                List.of("org_ref_id", "user_id"), violations);
        verifyUniqueConstraint("enterprise_policies", "uk_ent_policy_org",
                List.of("org_ref_id"), violations);
        verifyUniqueConstraint("enterprise_usage_records", "uk_ent_usage_idem",
                List.of("idempotency_key"), violations);
        verifyUniqueConstraint("mission_artifacts", "uk_mission_artifacts_aid",
                List.of("artifact_id"), violations);
        verifyUniqueConstraint("mission_artifacts", "uk_mission_artifacts_storage_key",
                List.of("storage_key"), violations);
        verifyUniqueConstraint("capability_skills", "uk_cap_skills_key_ver",
                List.of("skill_key", "version"), violations);
        verifyUniqueConstraint("plugins", "uk_plugins_key_ver",
                List.of("plugin_key", "version"), violations);
        verifyUniqueConstraint("plugin_audit_events", "uk_plugin_audit_event_id",
                List.of("event_id"), violations);
        verifyUniqueConstraint("mission_debates", "uk_mission_debates_did",
                List.of("debate_id"), violations);
        verifyUniqueConstraint("mission_reflections", "uk_mission_reflections_rid",
                List.of("reflection_id"), violations);
        verifyUniqueConstraint("agent_evolution_metrics", "uk_agent_evo_user_key",
                List.of("user_id", "agent_key"), violations);
        verifyUniqueConstraint("continuous_missions", "uk_continuous_missions_mid",
                List.of("mission_id"), violations);
        verifyUniqueConstraint("billing_subscriptions", "uk_billing_sub_org",
                List.of("org_ref_id"), violations);
        verifyUniqueConstraint("billing_webhook_events", "uk_billing_wh_prov_evt",
                List.of("provider", "event_id"), violations);
        verifyUniqueConstraint("user_notifications", "uk_user_notif_id",
                List.of("notification_id"), violations);
        verifyUniqueConstraint("self_dev_proposals", "uk_self_dev_prop_id",
                List.of("proposal_id"), violations);

        // 3. Check constraints (token-normalized via pg_get_constraintdef)
        verifyCheckConstraintExists("workflows", "chk_workflows_max_conc", violations);
        verifyCheckConstraintTokens("workflows", "workflows_status_check",
                List.of("CREATED", "RUNNING", "PAUSED", "COMPLETED", "FAILED", "CANCELLED"), violations);
        verifyCheckConstraintTokens("workflow_tasks", "workflow_tasks_status_check",
                List.of("PENDING", "RUNNING", "RETRYING", "COMPLETED", "FAILED", "SKIPPED", "CANCELLED"), violations);
        verifyCheckConstraintTokens("workflow_tasks", "chk_workflow_tasks_priority",
                List.of("LOW", "NORMAL", "HIGH", "CRITICAL"), violations);
        verifyCheckConstraintTokens("workflow_execution_tasks", "chk_wf_exec_tasks_priority",
                List.of("LOW", "NORMAL", "HIGH", "CRITICAL"), violations);
        verifyCheckConstraintTokens("orchestrator_outbox_events", "chk_orch_outbox_status",
                List.of("PENDING", "CLAIMED", "RETRY_WAIT", "PUBLISHED", "DEAD_LETTERED"), violations);
        verifyCheckConstraintExists("orchestrator_outbox_events", "chk_orch_outbox_attempts", violations);
        verifyCheckConstraintExists("orchestrator_outbox_events", "chk_orch_outbox_replay_count", violations);
        verifyCheckConstraintExists("orchestrator_outbox_replay_audit", "chk_orch_outbox_replay_seq", violations);
        verifyCheckConstraintTokens("orchestrator_outbox_replay_audit", "chk_orch_outbox_replay_prev_status",
                List.of("DEAD_LETTERED"), violations);
        verifyCheckConstraintTokens("orchestrator_outbox_replay_audit", "chk_orch_outbox_replay_res_status",
                List.of("PENDING"), violations);
        verifyCheckConstraintTokens("workflow_schedules", "chk_wf_schedules_type",
                List.of("CRON"), violations);
        verifyCheckConstraintTokens("workflow_schedules", "chk_wf_schedules_version_policy",
                List.of("PINNED_VERSION", "CURRENT_VERSION_AT_FIRE_TIME"), violations);
        verifyCheckConstraintTokens("workflow_schedules", "chk_wf_schedules_missed_policy",
                List.of("SKIP", "CATCH_UP_ONCE", "CATCH_UP_ALL"), violations);
        verifyCheckConstraintTokens("workflow_schedules", "chk_wf_schedules_concurrency_policy",
                List.of("ALLOW", "FORBID_OVERLAPPING", "SKIP_IF_RUNNING"), violations);
        verifyCheckConstraintExists("workflow_schedules", "chk_wf_schedules_generation", violations);
        verifyCheckConstraintExists("workflow_schedules", "chk_wf_schedules_pinned_ver", violations);
        verifyCheckConstraintExists("workflow_schedules", "chk_wf_schedules_pinned_policy", violations);
        verifyCheckConstraintTokens("schedule_executions", "chk_sched_exec_status",
                List.of("CLAIMED", "DISPATCHED", "SKIPPED_CONCURRENCY", "SKIPPED_MISSED", "FAILED"), violations);
        verifyCheckConstraintExists("schedule_executions", "chk_sched_exec_attempts", violations);
        verifyCheckConstraintTokens("capabilities", "chk_capabilities_status",
                List.of("ACTIVE", "DEPRECATED"), violations);
        verifyCheckConstraintExists("webhook_triggers", "chk_webhook_triggers_replay_win", violations);
        verifyCheckConstraintTokens("webhook_deliveries", "chk_webhook_delivery_status",
                List.of("ACCEPTED", "CLAIMED", "DISPATCHED", "DUPLICATE", "FAILED", "REJECTED"), violations);
        verifyCheckConstraintExists("webhook_deliveries", "chk_webhook_delivery_attempts", violations);
        verifyCheckConstraintTokens("human_waits", "chk_human_waits_type",
                List.of("APPROVAL", "SIGNAL"), violations);
        verifyCheckConstraintTokens("human_waits", "chk_human_waits_status",
                List.of("PENDING", "APPROVED", "REJECTED", "SIGNALLED", "CANCELLED", "TIMED_OUT"), violations);
        verifyCheckConstraintTokens("human_waits", "chk_human_waits_resume_status",
                List.of("NOT_REQUIRED", "DISPATCHED", "FAILED"), violations);
        verifyCheckConstraintTokens("form_submissions", "chk_form_submission_status",
                List.of("PENDING", "CLAIMED", "RETRY_WAIT", "DISPATCHED", "FAILED"), violations);
        verifyCheckConstraintExists("form_submissions", "chk_form_submission_attempts", violations);
        verifyCheckConstraintTokens("workflow_chain_dispatches", "chk_wf_chain_dispatch_status",
                List.of("PENDING", "CLAIMED", "RETRY_WAIT", "DISPATCHED", "FAILED", "SKIPPED"), violations);
        verifyCheckConstraintExists("workflow_chain_dispatches", "chk_wf_chain_dispatch_attempts", violations);
        verifyCheckConstraintExists("workflow_chain_dispatches", "chk_wf_chain_dispatch_depth", violations);
        verifyCheckConstraintTokens("connector_connections", "chk_connector_conn_provider",
                List.of("GITHUB", "GMAIL", "GOOGLE_SHEETS", "GOOGLE_DRIVE", "SLACK", "MICROSOFT_ONEDRIVE"), violations);
        verifyCheckConstraintTokens("connector_connections", "chk_connector_conn_auth_type",
                List.of("GITHUB_APP", "OAUTH2", "SIGNING_SECRET", "BOT_TOKEN"), violations);
        verifyCheckConstraintTokens("connector_connections", "chk_connector_conn_status",
                List.of("ACTIVE", "EXPIRED", "REVOKED", "ERROR"), violations);
        verifyCheckConstraintTokens("connector_subscriptions", "chk_connector_sub_provider",
                List.of("GITHUB", "GMAIL", "GOOGLE_SHEETS", "GOOGLE_DRIVE", "SLACK", "MICROSOFT_ONEDRIVE"), violations);
        verifyCheckConstraintTokens("connector_subscriptions", "chk_connector_sub_status",
                List.of("ACTIVE", "PAUSED", "DISABLED", "ERROR"), violations);
        verifyCheckConstraintExists("connector_subscriptions", "chk_connector_sub_poll_interval", violations);
        verifyCheckConstraintTokens("connector_deliveries", "chk_connector_delivery_status",
                List.of("ACCEPTED", "CLAIMED", "DISPATCHED", "FAILED"), violations);
        verifyCheckConstraintExists("connector_deliveries", "chk_connector_delivery_attempts", violations);
        verifyCheckConstraintTokens("agents", "chk_agents_status",
                List.of("ACTIVE", "DISABLED"), violations);
        verifyCheckConstraintTokens("agent_messages", "chk_agent_messages_type",
                List.of("HANDOFF", "DELEGATE", "ACCEPT", "REJECT", "CONTEXT_HANDOFF",
                        "RESULT_HANDOFF", "CLARIFY", "STATUS", "ESCALATE", "CANCEL"), violations);
        verifyCheckConstraintTokens("organizational_memory_entries", "chk_org_memory_scope",
                List.of("ORG", "WORKFLOW", "AGENT", "EXECUTION"), violations);
        verifyCheckConstraintTokens("missions", "chk_missions_state",
                List.of("DRAFT", "PLANNED", "AWAITING_APPROVAL", "APPROVED", "PROVISIONING",
                        "READY", "RUNNING", "PAUSED", "BLOCKED", "COMPLETED", "FAILED", "CANCELLED", "EXPIRED"), violations);
        verifyCheckConstraintTokens("enterprise_organizations", "chk_ent_org_status",
                List.of("ACTIVE", "SUSPENDED"), violations);
        verifyCheckConstraintTokens("enterprise_workspaces", "chk_ent_ws_status",
                List.of("ACTIVE", "ARCHIVED"), violations);
        verifyCheckConstraintTokens("enterprise_memberships", "chk_ent_member_status",
                List.of("ACTIVE", "INVITED", "REVOKED"), violations);
        verifyCheckConstraintTokens("enterprise_memberships", "chk_ent_member_role",
                List.of("PLATFORM_ADMIN", "ORGANIZATION_OWNER", "ORGANIZATION_ADMIN", "WORKSPACE_ADMIN",
                        "SECURITY_ADMIN", "BILLING_ADMIN", "MISSION_MANAGER", "AGENT_OPERATOR",
                        "APPROVER", "AUDITOR", "MEMBER", "VIEWER"), violations);
        verifyCheckConstraintExists("mission_artifacts", "chk_mission_artifacts_size", violations);
        verifyCheckConstraintTokens("mission_artifacts", "chk_mission_artifacts_backend",
                List.of("LOCAL", "MINIO"), violations);
        verifyCheckConstraintExists("mission_artifacts", "chk_mission_artifacts_retention", violations);

        // 4. Foreign keys
        verifyForeignKey("workflows", "depends_on_workflow_id", "workflows", violations);
        verifyForeignKey("workflow_tasks", "workflow_id", "workflows", violations);
        verifyForeignKey("workflow_executions", "workflow_id", "workflows", violations);
        verifyForeignKey("workflow_versions", "workflow_id", "workflows", violations);
        verifyForeignKey("workflow_executions", "version_id", "workflow_versions", violations);
        verifyForeignKey("workflow_schedules", "workflow_id", "workflows", violations);
        verifyForeignKeyWithDeleteRule("schedule_executions", "schedule_id", "workflow_schedules", "n", violations);
        verifyForeignKey("schedule_executions", "workflow_id", "workflows", violations);
        verifyForeignKeyWithDeleteRule("schedule_executions", "execution_id", "workflow_executions", "n", violations);
        verifyForeignKeyWithDeleteRule("schedule_executions", "resolved_version_id", "workflow_versions", "n", violations);
        verifyForeignKeyWithDeleteRule("orchestrator_outbox_replay_audit", "outbox_event_id",
                "orchestrator_outbox_events", "n", violations);
        verifyForeignKey("webhook_triggers", "workflow_id", "workflows", violations);
        verifyForeignKey("webhook_deliveries", "trigger_id", "webhook_triggers", violations);
        verifyForeignKeyWithDeleteRule("webhook_deliveries", "execution_id", "workflow_executions", "n", violations);
        verifyForeignKey("form_triggers", "workflow_id", "workflows", violations);
        verifyForeignKey("form_submissions", "form_trigger_id", "form_triggers", violations);
        verifyForeignKeyWithDeleteRule("form_submissions", "execution_id", "workflow_executions", "n", violations);
        verifyForeignKey("workflow_chain_dispatches", "parent_workflow_id", "workflows", violations);
        verifyForeignKeyWithDeleteRule("workflow_chain_dispatches", "parent_execution_id", "workflow_executions", "c", violations);
        verifyForeignKey("workflow_chain_dispatches", "child_workflow_id", "workflows", violations);
        verifyForeignKeyWithDeleteRule("workflow_chain_dispatches", "child_execution_id", "workflow_executions", "n", violations);
        verifyForeignKey("human_waits", "workflow_id", "workflows", violations);
        verifyForeignKey("human_waits", "execution_id", "workflow_executions", violations);
        verifyForeignKeyWithDeleteRule("mission_plan_versions", "mission_ref_id", "missions", "c", violations);
        verifyForeignKeyWithDeleteRule("mission_approvals", "mission_ref_id", "missions", "c", violations);
        verifyForeignKeyWithDeleteRule("mission_audit_events", "mission_ref_id", "missions", "c", violations);
        verifyForeignKeyWithDeleteRule("enterprise_workspaces", "org_ref_id", "enterprise_organizations", "c", violations);
        verifyForeignKeyWithDeleteRule("enterprise_memberships", "org_ref_id", "enterprise_organizations", "c", violations);
        verifyForeignKeyWithDeleteRule("enterprise_policies", "org_ref_id", "enterprise_organizations", "c", violations);
        verifyForeignKeyWithDeleteRule("enterprise_usage_records", "org_ref_id", "enterprise_organizations", "c", violations);
        verifyForeignKeyWithDeleteRule("enterprise_audit_events", "org_ref_id", "enterprise_organizations", "c", violations);
        verifyForeignKey("agent_messages", "workflow_id", "workflows", violations);
        verifyForeignKey("agent_messages", "execution_id", "workflow_executions", violations);

        // 5. Required NOT NULL columns
        verifyNotNull("workflows", "current_version", violations);
        verifyNotNull("workflow_tasks", "priority", violations);
        verifyNotNull("workflow_execution_tasks", "priority", violations);
        for (String col : List.of("workflow_id", "name", "schedule_type", "cron_expression", "timezone",
                "enabled", "paused", "version_policy", "missed_fire_policy", "concurrency_policy",
                "schedule_generation", "version", "created_at", "updated_at")) {
            verifyNotNull("workflow_schedules", col, violations);
        }
        for (String col : List.of("workflow_id", "scheduled_fire_at", "dispatch_status",
                "missed_fire_handled", "schedule_generation", "logical_dispatch_key", "created_at",
                "attempt_count", "max_attempts")) {
            verifyNotNull("schedule_executions", col, violations);
        }
        for (String col : List.of("workflow_id", "version_number", "name", "goal", "definition_json", "created_at")) {
            verifyNotNull("workflow_versions", col, violations);
        }
        for (String col : List.of("user_id", "secret_key", "encrypted_value", "iv", "key_version", "created_at", "updated_at")) {
            verifyNotNull("user_secrets", col, violations);
        }
        for (String col : List.of("workflow_id", "task_key", "depends_on_task_key")) {
            verifyNotNull("workflow_task_dependencies", col, violations);
        }
        for (String col : List.of("event_id", "aggregate_type", "aggregate_id", "event_type", "topic",
                "partition_key", "payload_json", "status", "attempt_count", "max_attempts",
                "next_attempt_at", "replay_count", "created_at", "updated_at")) {
            verifyNotNull("orchestrator_outbox_events", col, violations);
        }
        for (String col : List.of("event_id", "replay_sequence", "replayed_at",
                "initiated_by", "reason", "previous_status", "resulting_status")) {
            verifyNotNull("orchestrator_outbox_replay_audit", col, violations);
        }
        for (String col : List.of("capability_key", "version", "display_name", "category",
                "execution_type", "status", "created_at", "updated_at")) {
            verifyNotNull("capabilities", col, violations);
        }
        for (String col : List.of("user_id", "workflow_id", "trigger_key", "name", "event_type",
                "enabled", "encrypted_secret", "secret_iv", "secret_key_version",
                "replay_window_seconds", "created_at", "updated_at")) {
            verifyNotNull("webhook_triggers", col, violations);
        }
        for (String col : List.of("trigger_id", "delivery_id", "event_type", "request_timestamp",
                "status", "received_at", "attempt_count", "max_attempts", "next_attempt_at", "updated_at")) {
            verifyNotNull("webhook_deliveries", col, violations);
        }
        for (String col : List.of("payload_json", "locked_by", "locked_until", "dispatched_at")) {
            verifyColumnExists("webhook_deliveries", col, violations);
        }
        for (String col : List.of("dispatch_lease_until", "dispatch_claim_token")) {
            verifyColumnExists("schedule_executions", col, violations);
        }
        for (String col : List.of("user_id", "workflow_id", "execution_id", "wait_type", "prompt",
                "status", "resume_dispatch_status", "version", "created_at", "updated_at")) {
            verifyNotNull("human_waits", col, violations);
        }
        for (String col : List.of("user_id", "workflow_id", "form_key", "name", "fields_json",
                "enabled", "created_at", "updated_at")) {
            verifyNotNull("form_triggers", col, violations);
        }
        for (String col : List.of("form_trigger_id", "submission_key", "payload_json", "status",
                "attempt_count", "max_attempts", "next_attempt_at", "submitted_at", "updated_at")) {
            verifyNotNull("form_submissions", col, violations);
        }
        for (String col : List.of("parent_workflow_id", "parent_execution_id", "child_workflow_id",
                "user_id", "idempotency_key", "parent_completed_at", "chain_depth", "status",
                "attempt_count", "max_attempts", "next_attempt_at", "created_at", "updated_at")) {
            verifyNotNull("workflow_chain_dispatches", col, violations);
        }
        for (String col : List.of("user_id", "agent_key", "display_name", "role",
                "status", "version", "created_at", "updated_at")) {
            verifyNotNull("agents", col, violations);
        }
        for (String col : List.of("user_id", "workflow_id", "execution_id", "generation",
                "from_agent_key", "to_agent_key", "source_task_key", "target_task_key",
                "message_type", "idempotency_key", "created_at")) {
            verifyNotNull("agent_messages", col, violations);
        }
        for (String col : List.of("user_id", "scope", "scope_key", "memory_key",
                "value_json", "version", "created_at", "updated_at")) {
            verifyNotNull("organizational_memory_entries", col, violations);
        }

        // 6. Query-critical indexes (column-normalized via pg_index + pg_attribute)
        verifyIndexColumns("workflows", "idx_workflows_user_id_id", List.of("user_id", "id"), violations);
        verifyIndexColumns("workflows", "idx_workflows_user_status_id", List.of("user_id", "status", "id"), violations);
        verifyIndexColumns("workflows", "idx_workflows_scheduled_due", List.of("scheduled", "status", "scheduled_at"), violations);
        verifyIndexColumns("workflow_tasks", "idx_workflow_tasks_wf_order", List.of("workflow_id", "execution_order"), violations);
        verifyIndexColumns("workflow_tasks", "idx_workflow_tasks_wf_key", List.of("workflow_id", "task_key"), violations);
        verifyIndexColumns("workflow_executions", "idx_workflow_executions_wf_started", List.of("workflow_id", "started_at", "id"), violations);
        verifyIndexColumns("workflow_executions", "idx_workflow_executions_version", List.of("version_id"), violations);
        verifyIndexColumns("workflow_executions", "idx_workflow_executions_wf_status", List.of("workflow_id", "status"), violations);
        verifyIndexColumns("workflow_execution_tasks", "idx_wf_exec_tasks_exec_id", List.of("execution_id", "execution_order", "id"), violations);
        verifyIndexColumns("workflow_execution_tasks", "idx_wf_exec_tasks_wf_id", List.of("workflow_id", "execution_id"), violations);
        verifyIndexColumns("workflow_versions", "idx_wf_versions_wf_num", List.of("workflow_id", "version_number"), violations);
        verifyIndexColumns("workflow_schedules", "idx_wf_schedules_user_id", List.of("user_id", "id"), violations);
        verifyIndexColumns("workflow_schedules", "idx_wf_schedules_due_claim",
                List.of("enabled", "paused", "next_fire_at", "claim_expires_at"), violations);
        verifyIndexColumns("schedule_executions", "idx_sched_exec_schedule_ts",
                List.of("schedule_id", "scheduled_fire_at", "id"), violations);
        verifyPartialIndexColumns("schedule_executions", "idx_sched_exec_lease",
                List.of("dispatch_status", "dispatch_lease_until", "id"), violations);
        verifyIndexColumns("execution_events", "idx_execution_events_wf_ts", List.of("workflow_id", "timestamp", "id"), violations);
        verifyIndexColumns("user_secrets", "idx_user_secrets_user", List.of("user_id"), violations);
        verifyPartialIndexColumns("orchestrator_outbox_events", "idx_orch_outbox_active_poll",
                List.of("status", "next_attempt_at", "id"), violations);
        verifyPartialIndexColumns("orchestrator_outbox_events", "idx_orch_outbox_aggregate_active",
                List.of("aggregate_id", "id"), violations);
        verifyPartialIndexColumns("orchestrator_outbox_events", "idx_orch_outbox_published_cleanup",
                List.of("published_at", "id"), violations);
        verifyIndexColumns("orchestrator_outbox_replay_audit", "idx_orch_outbox_replay_audit_event",
                List.of("event_id", "replay_sequence"), violations);
        verifyIndexColumns("orchestrator_outbox_replay_audit", "idx_orch_outbox_replay_audit_outbox_id",
                List.of("outbox_event_id"), violations);
        verifyIndexColumns("capabilities", "idx_capabilities_status_category",
                List.of("status", "category", "capability_key"), violations);
        verifyIndexColumns("capabilities", "idx_capabilities_key_created",
                List.of("capability_key", "created_at", "id"), violations);
        verifyIndexColumns("webhook_triggers", "idx_webhook_triggers_user",
                List.of("user_id", "id"), violations);
        verifyIndexColumns("webhook_triggers", "idx_webhook_triggers_workflow",
                List.of("workflow_id"), violations);
        verifyIndexColumns("webhook_deliveries", "idx_webhook_deliveries_trigger_ts",
                List.of("trigger_id", "received_at", "id"), violations);
        verifyPartialIndexColumns("webhook_deliveries", "idx_webhook_deliveries_active_poll",
                List.of("status", "next_attempt_at", "id"), violations);
        verifyIndexColumns("human_waits", "idx_human_waits_user_status",
                List.of("user_id", "status", "created_at", "id"), violations);
        verifyIndexColumns("human_waits", "idx_human_waits_exec_status",
                List.of("execution_id", "status"), violations);
        verifyPartialIndexColumns("human_waits", "idx_human_waits_pending_expires",
                List.of("expires_at", "id"), violations);
        verifyPartialUniqueIndexExists("human_waits", "uk_human_waits_active_exec_task", violations);
        verifyIndexColumns("agents", "idx_agents_user_status",
                List.of("user_id", "status", "id"), violations);
        verifyIndexColumns("agent_messages", "idx_agent_messages_exec_created",
                List.of("execution_id", "created_at", "id"), violations);
        verifyIndexColumns("agent_messages", "idx_agent_messages_wf_exec",
                List.of("workflow_id", "execution_id"), violations);
        verifyIndexColumns("organizational_memory_entries", "idx_org_memory_user_scope",
                List.of("user_id", "scope", "scope_key", "updated_at", "id"), violations);
        verifyPartialIndexColumns("organizational_memory_entries", "idx_org_memory_user_expires",
                List.of("user_id", "expires_at"), violations);
        verifyPartialUniqueIndexExists("workflow_executions", "uk_workflow_executions_wf_user_idem_key", violations);

        if (!violations.isEmpty()) {
            String message = "orchestrator-service PostgreSQL schema invariant verification failed: "
                    + String.join("; ", violations);
            log.error(message);
            throw new IllegalStateException(message);
        }
        log.info("orchestrator-service PostgreSQL schema invariants verified cleanly");
    }

    private boolean isPostgreSql() {
        return Boolean.TRUE.equals(jdbcTemplate.execute((ConnectionCallback<Boolean>) conn ->
                "PostgreSQL".equalsIgnoreCase(conn.getMetaData().getDatabaseProductName())
        ));
    }

    private void verifyIdentityOrDefault(String table, String column, List<String> violations) {
        List<String> rows = jdbcTemplate.query(
                """
                SELECT CASE WHEN is_identity = 'YES' OR column_default IS NOT NULL THEN 'OK' ELSE 'MISSING' END
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, column
        );
        if (rows.isEmpty() || !"OK".equals(rows.get(0))) {
            violations.add("Missing identity/default generator on " + table + "." + column);
        }
    }

    private void verifyNotNull(String table, String column, List<String> violations) {
        List<String> rows = jdbcTemplate.query(
                """
                SELECT is_nullable
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, column
        );
        if (rows.isEmpty() || !"NO".equalsIgnoreCase(rows.get(0))) {
            violations.add("Column " + table + "." + column + " must be NOT NULL (found is_nullable=" + rows + ")");
        }
    }

    private void verifyColumnExists(String table, String column, List<String> violations) {
        List<String> rows = jdbcTemplate.query(
                """
                SELECT data_type
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, column
        );
        if (rows.isEmpty()) {
            violations.add("Missing required column " + table + "." + column);
        }
    }

    private void verifyUniqueConstraint(String table, String constraintName, List<String> expectedCols, List<String> violations) {
        List<String> actualCols = jdbcTemplate.query(
                """
                SELECT a.attname
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord) ON true
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND c.conname = ?
                  AND c.contype = 'u'
                ORDER BY k.ord
                """,
                (rs, rowNum) -> rs.getString(1),
                table, constraintName
        );
        if (!expectedCols.equals(actualCols)) {
            violations.add("Unique constraint " + constraintName + " on " + table
                    + " expected columns " + expectedCols + " but found " + actualCols);
        }
    }

    private static final Pattern QUOTED_LITERAL_PATTERN = Pattern.compile("'([^']+)'");

    private void verifyCheckConstraintTokens(String table, String constraintName, List<String> requiredTokens, List<String> violations) {
        List<String> defs = jdbcTemplate.query(
                """
                SELECT pg_get_constraintdef(c.oid)
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND c.conname = ?
                  AND c.contype = 'c'
                """,
                (rs, rowNum) -> rs.getString(1),
                table, constraintName
        );
        if (defs.isEmpty()) {
            violations.add("Missing CHECK constraint " + constraintName + " on " + table);
            return;
        }
        Set<String> actualTokens = new LinkedHashSet<>();
        Matcher matcher = QUOTED_LITERAL_PATTERN.matcher(defs.get(0));
        while (matcher.find()) {
            actualTokens.add(matcher.group(1));
        }
        Set<String> expectedSet = new LinkedHashSet<>(requiredTokens);
        for (String token : expectedSet) {
            if (!actualTokens.contains(token)) {
                violations.add("CHECK constraint " + constraintName + " on " + table + " missing required value '" + token + "'");
            }
        }
        Set<String> unexpected = new LinkedHashSet<>(actualTokens);
        unexpected.removeAll(expectedSet);
        if (!unexpected.isEmpty()) {
            violations.add("CHECK constraint " + constraintName + " on " + table + " contains unexpected value(s) " + unexpected);
        }
    }

    private void verifyForeignKey(String table, String column, String targetTable, List<String> violations) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_class rt ON c.confrelid = rt.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(c.conkey)
                WHERE n.nspname = 'public'
                  AND c.contype = 'f'
                  AND t.relname = ?
                  AND a.attname = ?
                  AND rt.relname = ?
                """,
                Integer.class,
                table, column, targetTable
        );
        if (count == null || count == 0) {
            violations.add("Missing foreign key on " + table + "." + column + " -> " + targetTable);
        }
    }

    private void verifyCheckConstraintExists(String table, String constraintName, List<String> violations) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND c.conname = ?
                  AND c.contype = 'c'
                """,
                Integer.class,
                table, constraintName
        );
        if (count == null || count == 0) {
            violations.add("Missing CHECK constraint " + constraintName + " on " + table);
        }
    }

    private void verifyForeignKeyWithDeleteRule(String table, String column, String targetTable,
                                                String expectedConfDelType, List<String> violations) {
        List<String> delTypes = jdbcTemplate.query(
                """
                SELECT c.confdeltype::text
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                JOIN pg_class rt ON c.confrelid = rt.oid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(c.conkey)
                WHERE n.nspname = 'public'
                  AND c.contype = 'f'
                  AND t.relname = ?
                  AND a.attname = ?
                  AND rt.relname = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, column, targetTable
        );
        if (delTypes.isEmpty() || !expectedConfDelType.equals(delTypes.get(0))) {
            violations.add("Foreign key on " + table + "." + column + " -> " + targetTable
                    + " expected confdeltype='" + expectedConfDelType + "' but found " + delTypes);
        }
    }

    private void verifyPartialIndexColumns(String table, String indexName, List<String> expectedCols, List<String> violations) {
        verifyIndexColumns(table, indexName, expectedCols, violations);
        List<String> predicates = jdbcTemplate.query(
                """
                SELECT pg_get_expr(ix.indpred, ix.indrelid)
                FROM pg_class t
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_index ix ON t.oid = ix.indrelid
                JOIN pg_class i ON i.oid = ix.indexrelid
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND i.relname = ?
                """,
                (rs, rowNum) -> rs.getString(1),
                table, indexName
        );
        if (predicates.isEmpty() || predicates.get(0) == null || predicates.get(0).isBlank()) {
            violations.add("Index " + indexName + " on " + table + " must be a partial index with a WHERE predicate");
        }
    }

    private void verifyPartialUniqueIndexExists(String table, String indexName, List<String> violations) {
        List<String> predicates = jdbcTemplate.query(
                """
                SELECT pg_get_expr(ix.indpred, ix.indrelid)
                FROM pg_class t
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_index ix ON t.oid = ix.indrelid
                JOIN pg_class i ON i.oid = ix.indexrelid
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND i.relname = ?
                  AND ix.indisunique = true
                """,
                (rs, rowNum) -> rs.getString(1),
                table, indexName
        );
        if (predicates.isEmpty() || predicates.get(0) == null || predicates.get(0).isBlank()) {
            violations.add("Missing partial unique index " + indexName + " on " + table);
        }
    }

    private void verifyIndexColumns(String table, String indexName, List<String> expectedCols, List<String> violations) {
        List<String> actualCols = jdbcTemplate.query(
                """
                SELECT a.attname
                FROM pg_class t
                JOIN pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_index ix ON t.oid = ix.indrelid
                JOIN pg_class i ON i.oid = ix.indexrelid
                JOIN unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) ON true
                JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE n.nspname = 'public'
                  AND t.relname = ?
                  AND i.relname = ?
                ORDER BY k.ord
                """,
                (rs, rowNum) -> rs.getString(1),
                table, indexName
        );
        if (!expectedCols.equals(actualCols)) {
            violations.add("Index " + indexName + " on " + table + " expected columns " + expectedCols + " but found " + actualCols);
        }
    }
}
