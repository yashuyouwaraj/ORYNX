import type {
  IntegrationAvailability,
  IntegrationCapability,
  IntegrationCategory,
  InternalInfrastructureNote,
} from "@/types/integration";

export const INTEGRATION_CATEGORIES: IntegrationCategory[] = [
  "API & HTTP",
  "Webhooks",
  "Security & Credentials",
  "Developer Tools",
  "Messaging",
  "Data & Storage",
  "Cloud & Infrastructure",
  "Monitoring & Observability",
];

export const INTEGRATION_AVAILABILITIES: IntegrationAvailability[] = [
  "Available",
  "Configurable",
  "Supported via HTTP",
  "Planned",
  "Not implemented",
];

export const INTERNAL_INFRASTRUCTURE_NOTES: InternalInfrastructureNote[] = [
  {
    component: "Apache Kafka",
    role: "Internal orchestrator-to-execution event streaming and outbox delivery.",
    externalIntegration: false,
  },
  {
    component: "Redis",
    role: "Internal admission control, distributed locking, and JWT revocation store.",
    externalIntegration: false,
  },
  {
    component: "PostgreSQL",
    role: "Internal workflow, task, checkpoint, and encrypted secrets persistence.",
    externalIntegration: false,
  },
  {
    component: "OpenTelemetry & Grafana",
    role: "Internal platform telemetry, trace correlation, and metrics dashboards.",
    externalIntegration: false,
  },
];

export const INTEGRATION_CAPABILITIES: IntegrationCapability[] = [
  {
    id: "outbound-http-rest",
    name: "Outbound HTTP / REST API",
    category: "API & HTTP",
    description:
      "Execute outbound HTTP/1.1 requests to external REST endpoints directly from workflow DAGs with SSRF protection and runtime secret resolution.",
    capabilityType: "Native Task Handler (HTTP_CALL)",
    availability: "Available",
    configMethod: "Workflow Designer or POST /api/v1/workflows task config",
    authRequirement:
      "Optional {{secret:KEY}} placeholders in headers or body (stored in Tenant Secrets before workflow creation).",
    taskType: "HTTP_CALL",
    supportedFeatures: [
      "HTTP methods: GET, POST, PUT, PATCH, DELETE",
      "Custom JSON headers and string request body",
      "Task timeoutMs (100–300,000 ms) and maxRetries (0–10) with exponential backoff & jitter",
      "Upstream dataflow expressions: {{tasks.<key>.output.<field>}} in URL, headers, and body",
      "Deterministic Idempotency-Key header added automatically if omitted",
      "Outputs exposed to downstream tasks: statusCode, body, json (if JSON), and allowlisted headers",
    ],
    securityNotes: [
      "SsrfProtectionValidator enforces http/https only, blocks localhost, private IPv4/IPv6, link-local, and cloud metadata (169.254.169.254).",
      "Connects directly to DNS-validated pinned IP addresses to prevent DNS rebinding (TOCTOU).",
      "Follows up to 3 redirects with SSRF re-validation and strips Authorization headers on cross-origin redirects.",
      "URL userInfo credentials (https://user:pass@...) are rejected by both frontend and DagValidator.",
      "Response body is capped at 32 KB.",
    ],
    limitations: [
      "No OAuth 2.0 token refresh flow; static/rotated bearer tokens or API keys must be stored in Tenant Secrets.",
      "Secrets referenced via {{secret:KEY}} must already exist in Tenant Secrets when creating the workflow.",
    ],
    exampleConfig: {
      title: "HTTP_CALL Task Config (POST with Tenant Secret)",
      payload: {
        taskKey: "sync_records",
        name: "Sync Records",
        taskType: "HTTP_CALL",
        timeoutMs: 30000,
        maxRetries: 2,
        config: {
          method: "POST",
          url: "https://api.example.com/v1/ingest",
          headers: {
            Authorization: "Bearer {{secret:API_INGEST_TOKEN}}",
            "Content-Type": "application/json",
          },
          body: "{\"batch\":\"{{tasks.prepare_batch.output.result}}\"}",
        },
      },
    },
    primaryAction: {
      label: "Configure in Designer",
      href: "/designer",
    },
  },
  {
    id: "outbound-webhooks",
    name: "Outbound Webhooks",
    category: "Webhooks",
    description:
      "Deliver event notifications, alerts, and workflow outputs to external webhook receivers using HTTP_CALL POST, PUT, or PATCH tasks.",
    capabilityType: "HTTP_CALL Webhook Delivery",
    availability: "Supported via HTTP",
    configMethod: "HTTP_CALL task in Workflow Designer or Templates",
    authRequirement:
      "Optional {{secret:KEY}} in Authorization or custom webhook signature header.",
    taskType: "HTTP_CALL",
    supportedFeatures: [
      "POST/PUT/PATCH JSON payloads to HTTPS webhook endpoints",
      "Retry policy with configurable initialBackoffMs, maxBackoffMs, backoffMultiplier, and jitter",
      "Conditional delivery using task `when` predicates on upstream task outputs",
    ],
    securityNotes: [
      "Webhook URLs are subject to full SSRF protection and cannot target internal or private network addresses.",
      "Resolved {{secret:KEY}} values are scrubbed from execution errors, logs, checkpoints, and OpenTelemetry spans.",
    ],
    limitations: [
      "No dedicated webhook subscription registry or automatic HMAC payload signing helper.",
      "Inbound webhook triggers are NOT implemented; see Inbound Webhook Triggers for details.",
    ],
    exampleConfig: {
      title: "Outbound Webhook HTTP_CALL Example",
      payload: {
        taskKey: "notify_webhook",
        name: "Dispatch Webhook",
        taskType: "HTTP_CALL",
        timeoutMs: 15000,
        maxRetries: 2,
        config: {
          method: "POST",
          url: "https://hooks.example.com/events",
          headers: {
            Authorization: "Bearer {{secret:WEBHOOK_TOKEN}}",
          },
          body: "{\"status\":\"{{tasks.upstream_task.output.status}}\"}",
        },
      },
    },
    primaryAction: {
      label: "Browse Templates",
      href: "/templates",
    },
  },
  {
    id: "tenant-secrets-vault",
    name: "Tenant Secrets Vault",
    category: "Security & Credentials",
    description:
      "Encrypted per-tenant credential store (/api/v1/secrets) used to inject API tokens and webhook keys into HTTP_CALL tasks without exposing values.",
    capabilityType: "Backend Secrets Infrastructure",
    availability: "Configurable",
    configMethod: "Tenant & Organization page (/organization) -> /api/v1/secrets",
    authRequirement: "Authenticated OrynX user session (JWT Bearer token).",
    supportedFeatures: [
      "Create, list metadata, and delete scoped secrets via /api/v1/secrets",
      "AES-GCM encryption at rest via AesGcmSecretCipher",
      "Runtime resolution of {{secret:KEY}} placeholders exclusively inside HTTP_CALL headers and body",
      "Creation-time ownership verification (WorkflowService.validateSecretOwnership)",
    ],
    securityNotes: [
      "Secret values are write-only; GET /api/v1/secrets returns metadata (id, secretKey, timestamps) only.",
      "DagValidator rejects {{secret:...}} in non-HTTP_CALL tasks, `when` conditions, and URLs.",
      "Secret values are never stored in browser localStorage or returned in API responses.",
    ],
    limitations: [
      "No automatic secret rotation, external KMS/Vault sync, or OAuth token lifecycle management.",
    ],
    primaryAction: {
      label: "Manage Tenant Secrets",
      href: "/organization",
    },
  },
  {
    id: "inbound-webhooks",
    name: "Inbound Webhook Triggers",
    category: "Webhooks",
    description:
      "Receive external HTTP webhook events signed with HMAC-SHA256 to automatically start OrynX workflow executions.",
    capabilityType: "Inbound Event Trigger",
    availability: "Available",
    configMethod: "Webhooks page (/webhooks) -> /api/v1/webhooks",
    authRequirement:
      "Authenticated JWT to manage triggers; HMAC-SHA256 signature header on external ingress calls.",
    supportedFeatures: [
      "Register and manage workflow-bound triggers via /api/v1/webhooks",
      "HMAC-SHA256 payload signature verification on POST /api/v1/webhooks/ingest/{publicKey}",
      "Durable delivery audit history with replay/deduplication protection",
    ],
    securityNotes: [
      "Webhook signing secrets are write-once/masked and verified with constant-time HMAC comparison.",
      "Unauthenticated requests without a valid HMAC signature are rejected.",
    ],
    limitations: [
      "Ingress triggers start the bound workflow directly; custom payload-to-DAG mapping relies on workflow execution input.",
    ],
    primaryAction: {
      label: "Manage Webhooks",
      href: "/webhooks",
    },
  },
  {
    id: "gmail-connector",
    name: "Gmail",
    category: "Messaging",
    description:
      "Native Google Gmail email trigger and send/read actions. Google OAuth2 is not implemented; authenticated Gmail REST calls require an external OAuth proxy via HTTP_CALL.",
    capabilityType: "Planned Native Connector (HTTP_CALL Workaround)",
    availability: "Planned",
    configMethod: "Native connector not implemented (HTTP_CALL workaround via external OAuth proxy)",
    authRequirement:
      "Google OAuth2 3LO is not implemented in OrynX. Store an external proxy key in Tenant Secrets if calling via HTTP_CALL.",
    supportedFeatures: [
      "Can call an external authenticated mail relay or REST bridge via HTTP_CALL + {{secret:MAIL_BRIDGE_KEY}}",
    ],
    securityNotes: [
      "OrynX does not store Google OAuth2 refresh tokens or manage Gmail scopes.",
    ],
    limitations: [
      "No native Gmail OAuth2 login, inbox watch trigger, or MIME attachment builder.",
    ],
  },
  {
    id: "excel-connector",
    name: "Microsoft Excel / Spreadsheets",
    category: "Data & Storage",
    description:
      "Native Microsoft Excel / Graph workbook row read and append connector. Microsoft OAuth2 is not implemented; Graph REST calls require an external auth proxy via HTTP_CALL.",
    capabilityType: "Planned Native Connector (HTTP_CALL Workaround)",
    availability: "Planned",
    configMethod: "Native connector not implemented (HTTP_CALL workaround via external Graph proxy)",
    authRequirement:
      "Microsoft Entra / Graph OAuth2 is not implemented in OrynX.",
    supportedFeatures: [
      "Can invoke an external spreadsheet/Graph REST proxy via HTTP_CALL + {{secret:SPREADSHEET_PROXY_KEY}}",
    ],
    securityNotes: [
      "OrynX does not store Microsoft OAuth2 tokens or parse local .xlsx files directly.",
    ],
    limitations: [
      "No native Excel workbook picker, OAuth2 token refresh, or spreadsheet row trigger.",
    ],
  },
  {
    id: "google-sheets-connector",
    name: "Google Sheets",
    category: "Data & Storage",
    description:
      "Native Google Sheets row append, lookup, and update connector. Google OAuth2 is not implemented; Sheets API calls require an external auth proxy via HTTP_CALL.",
    capabilityType: "Planned Native Connector (HTTP_CALL Workaround)",
    availability: "Planned",
    configMethod: "Native connector not implemented (HTTP_CALL workaround via external Sheets proxy)",
    authRequirement:
      "Google OAuth2 / Service Account signing is not implemented in OrynX.",
    supportedFeatures: [
      "Can invoke an external Google Sheets REST bridge via HTTP_CALL + {{secret:SHEETS_PROXY_KEY}}",
    ],
    securityNotes: [
      "OrynX does not store Google OAuth2 refresh tokens or service account private keys.",
    ],
    limitations: [
      "No native spreadsheet/tab picker or Google Sheets row-added trigger.",
    ],
  },
  {
    id: "github-connector",
    name: "GitHub",
    category: "Developer Tools",
    description:
      "Native GitHub repository, pull request, and Actions connector. Currently only generic REST API calls are possible via HTTP_CALL.",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native connector not implemented (HTTP_CALL workaround available)",
    authRequirement: "Personal Access Token stored in Tenant Secrets if using HTTP_CALL.",
    supportedFeatures: [
      "Can call GitHub REST API v3 endpoints generically using HTTP_CALL + {{secret:GITHUB_TOKEN}}",
    ],
    securityNotes: [
      "OAuth App / GitHub App installation flow is not implemented.",
    ],
    limitations: [
      "No native GitHub connector, repository picker, or inbound GitHub webhook trigger.",
    ],
  },
  {
    id: "slack-connector",
    name: "Slack",
    category: "Messaging",
    description:
      "Native Slack workspace messaging and channel notification connector. Outbound Slack webhooks can be invoked via HTTP_CALL.",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native connector not implemented (HTTP_CALL webhook workaround available)",
    authRequirement: "Incoming Webhook URL or Bot Token in Tenant Secrets if using HTTP_CALL.",
    supportedFeatures: [
      "Can POST JSON messages to Slack Incoming Webhooks or chat.postMessage via HTTP_CALL",
    ],
    securityNotes: [
      "Slack OAuth workspace installation is not implemented.",
    ],
    limitations: [
      "No native channel selector, Block Kit builder, or interactive Slack slash-command ingress.",
    ],
  },
  {
    id: "discord-connector",
    name: "Discord",
    category: "Messaging",
    description:
      "Native Discord bot and channel notification connector. Outbound Discord webhooks can be called via HTTP_CALL.",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native connector not implemented (HTTP_CALL webhook workaround available)",
    authRequirement: "Webhook token or Bot token stored in Tenant Secrets if using HTTP_CALL.",
    supportedFeatures: [
      "Can POST webhook payloads to Discord webhook URLs via HTTP_CALL",
    ],
    securityNotes: [
      "Discord OAuth2 and Gateway events are not implemented.",
    ],
    limitations: [
      "No native Discord connector or inbound interaction verification.",
    ],
  },
  {
    id: "jira-connector",
    name: "Jira",
    category: "Developer Tools",
    description:
      "Native Atlassian Jira issue creation and transition connector.",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native connector not implemented (REST API calls possible via HTTP_CALL)",
    authRequirement: "Atlassian API token in Tenant Secrets if using HTTP_CALL.",
    supportedFeatures: [
      "Can invoke Jira REST API endpoints generically via HTTP_CALL",
    ],
    securityNotes: [
      "Atlassian OAuth 2.0 (3LO) is not implemented.",
    ],
    limitations: [
      "No native issue schema mapping or Jira webhook listener.",
    ],
  },
  {
    id: "stripe-connector",
    name: "Stripe",
    category: "API & HTTP",
    description:
      "Native Stripe billing and payment event connector.",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native connector not implemented (REST API calls possible via HTTP_CALL)",
    authRequirement: "Stripe secret key in Tenant Secrets if using HTTP_CALL.",
    supportedFeatures: [
      "Can call Stripe REST endpoints via HTTP_CALL with {{secret:STRIPE_API_KEY}}",
    ],
    securityNotes: [
      "Stripe webhook signature verification ingress is not implemented.",
    ],
    limitations: [
      "No native Stripe event triggers or typed billing actions.",
    ],
  },
  {
    id: "aws-connector",
    name: "AWS Services",
    category: "Cloud & Infrastructure",
    description:
      "Native AWS SDK integrations (S3, SQS, Lambda, EventBridge).",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native connector not implemented",
    authRequirement: "IAM / SigV4 signing is not supported natively in HTTP_CALL.",
    supportedFeatures: [],
    securityNotes: [
      "AWS SigV4 request signing and IAM role assumption are not implemented in execution-service.",
    ],
    limitations: [
      "Cannot invoke AWS APIs requiring SigV4 signing without an external authenticated HTTP proxy.",
    ],
  },
  {
    id: "postgresql-external",
    name: "External PostgreSQL",
    category: "Data & Storage",
    description:
      "Query or mutate external PostgreSQL databases directly from workflow tasks.",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native SQL task handler not implemented",
    authRequirement: "Requires dedicated backend SQL task handler.",
    supportedFeatures: [],
    securityNotes: [
      "OrynX's internal PostgreSQL instance is strictly for platform state, not external user queries.",
    ],
    limitations: [
      "DagValidator only permits NOOP, ECHO, TRANSFORM, SIMULATED, and HTTP_CALL task types.",
    ],
  },
  {
    id: "monitoring-receivers",
    name: "Monitoring & Alert Receivers",
    category: "Monitoring & Observability",
    description:
      "Native PagerDuty, Opsgenie, or Datadog incident connectors. Outbound alert webhooks can be sent via HTTP_CALL.",
    capabilityType: "Planned Native Connector",
    availability: "Planned",
    configMethod: "Native connector not implemented (HTTP_CALL webhook workaround available)",
    authRequirement: "Receiver API/routing key in Tenant Secrets if using HTTP_CALL.",
    supportedFeatures: [
      "Can dispatch alert payloads to HTTPS webhook endpoints via HTTP_CALL",
    ],
    securityNotes: [
      "Platform telemetry uses internal OpenTelemetry/Prometheus/Grafana, separate from workflow alert tasks.",
    ],
    limitations: [
      "No native incident lifecycle sync or bidirectional acknowledgment.",
    ],
  },
];
