# Antigravity Slash Commands (`/`)

In Antigravity, typing `/` in the chat input opens the slash command menu for:
1. **Built-in workflow & session commands**
2. **CLI (`agy`) / utility commands**
3. **Every active skill** (`/<skill-name>`, which provides first-class slash command support)

---

## 1. Core Chat Workflow Slash Commands

| Command | Description |
| --- | --- |
| `/goal` | Run a long-running task (e.g., overnight) where the agent is extra thorough and does not stop until the goal is fully achieved. |
| `/compact` | Compact or summarize the current conversation to free up context window space (supports optional instructions, e.g. `/compact <message>`). |
| `/schedule` | Run an instruction on a recurring schedule (cron) or set a one-time timer. |
| `/browser` | Tasks involving web browsing, searching the web, or interacting with live web applications. |
| `/plan` | Research the codebase and create a structured implementation plan before making edits. |
| `/grill-me` | Align on a plan through an interactive interview to resolve design decisions. |
| `/teamwork` | Large projects that benefit from a team of autonomous agents working together. |
| `/learn` | Persist a corrected behavior or complex setup so the agent remembers it for future tasks. |
| `/boost` | Complex coding or research projects requiring deep thinking, strategic planning, multiple perspectives, and rigorous verification. |

---

## 2. Feature & Plugin Slash Commands

| Command | Description |
| --- | --- |
| `/swarm` | Launch and coordinate a multi-agent swarm on the shared Swarm message board. |
| `/automation` | Interactive guide to design, create, verify, and troubleshoot scheduled background automations. |
| `/plugin` | Manage, enable, disable, install, uninstall, or create Antigravity plugins. |

---

## 3. Session, Utility & CLI (`agy`) Slash Commands

| Command | Description |
| --- | --- |
| `/clear` (alias `/new`) | Clear the current conversation history and start a fresh thread. |
| `/rewind` (alias `/undo`) | Step back through conversation history and file modifications. |
| `/config` (alias `/settings`) | Open the configuration / settings overlay (CLI `agy`). |
| `/model` | Switch between available Gemini model tiers (CLI `agy`). |
| `/mcp` | List active Model Context Protocol (MCP) servers and connected tools (CLI `agy`). |
| `/help` (alias `?`) | Display available slash commands and shortcuts (CLI `agy`). |
| `/exit` | Exit the `agy` CLI session. |
| `/quit` | Exit the `agy` CLI session. |

---

## 4. Skill Slash Commands (`/<skill-name>`)

Every active skill in this environment can also be invoked directly with `/<skill-name>` in chat (see [ANTIGRAVITY_SKILLS.md](file:///d:/Full%20Stack/Project/OrynX/ANTIGRAVITY_SKILLS.md) for full details):

### Built-in Skills
- `/agy-customizations`
- `/antigravity-guide`
- `/automation`
- `/conversations`
- `/generative_ui`
- `/mcp-app-development`
- `/migrate-agent-settings`
- `/migrate-workflows`
- `/plugin`
- `/run-workflow`
- `/swarm_monitor`
- `/swarm_pane`
- `/ui-plugin-navigation`

### Design & UI Skills
- `/banner-design`
- `/brand`
- `/design`
- `/design-system`
- `/slides`
- `/ui-styling`
- `/ui-ux-pro-max`

### Gravitas Engineering Skills
- `/gravitas`
- `/gravitas-highstakes`

### Google Cloud Data Agent Kit (DAK) Skills
- `/accidental-data-loss-prevention`
- `/bigquery-data-transfer-service`
- `/building-data-apps`
- `/cloud-databases-onboarding`
- `/dak-setup`
- `/data-autocleaning`
- `/dataform-bigquery`
- `/dbt-bigquery`
- `/discover-assets`
- `/enforcing-resource-attribution`
- `/gcp-data-pipelines`
- `/gcp-dataflow`
- `/gcp-pipeline-orchestration`
- `/gcp-pipeline-resource-provisioning`
- `/gcp-spark`
- `/gcp-spark-observability`
- `/gcp-spark-troubleshooting`
- `/gcs-security-assessment`
- `/google-cloud-storage-basics`
- `/google-cloud-storage-bucket-architect`
- `/google-cloud-storage-fuse`
- `/managing-python-dependencies`
- `/ml-best-practices`
- `/notebook-guidance`
- `/resolving-mcp-region-configs`
- `/schema-mapping`
