# MCP configuration writes are compare-and-set guarded, deployment-checked, and audited in one transaction

- **Status:** Accepted
- **Revisions:** v1 2026-11-25 (initial)
- **Deciders:** Nam Huynh
- **Guard:** `McpConfigurationStoreTest`, `McpConfigurationAuditTest`, `SystemResourceMcpConfigurationTest`, `AlertMatchingTest`, `McpToolManagementIT`
- **Related:** #39217, ADR:2026-11-04-mcp-read-only-mode-hides-write-tools, ADR:2026-11-05-mcp-admins-can-disable-single-tools, ADR:2026-11-12-mcp-turns-off-at-request-time

## Context

`mcpConfiguration` governs OAuth origins, redirect allowlists, dynamic client registration,
read-only mode, offered tools, and disabled MCP tools. Previously, `PUT /v1/system/mcp/config` and
generic `/v1/system/settings` overwrote the whole setting without optimistic concurrency or a
`ChangeEvent` audit record, so concurrent saves of server settings and tool controls could clobber
each other, and generic `/v1/system/settings` writes could mutate `mcpConfiguration` without URI
validation or audit logging.

## Decision

- Route all `mcpConfiguration` writes — `PUT /v1/system/mcp/config`,
  `PUT /v1/system/mcp/tools/policy`, `PUT /v1/system/settings` (`mcpConfiguration`),
  `PATCH /v1/system/settings/mcpConfiguration`, and
  `POST /v1/system/settings/source/mcpConfiguration/adopt` — through `McpConfigurationStore`,
  validating JSR-303 constraints (`maxResponseChars`, etc.), URI rules, and non-blank
  `disabledTools`.
- Persist writes through `McpConfigurationStore` using `insertSettingsIfAbsent` and
  `updateSettingsIfCurrent` (up to 5 compare-and-set attempts, answering `412 Precondition Failed`
  when concurrent writes keep winning), while enforcing `SettingsWriteGuard.assertWritable` for
  deployment-owned fields (`409 Conflict`). Direct MCP endpoints (`/mcp/config` and
  `/mcp/tools/policy`) reload the saving server immediately and acknowledge the local write; generic
  `/system/settings` writes leave the local write unacknowledged so `SettingsChangeWatcher` applies
  and retries the reload on every server (`ADR:2026-11-12-mcp-turns-off-at-request-time` v3), while announcing via
  `SettingsChangeAnnouncer`.
- `PUT /v1/system/mcp/tools/policy` updates only `readOnly` and `disabledTools` on top of the
  latest stored `mcpConfiguration`, and `PUT /v1/system/mcp/config` preserves stored `readOnly`,
  `disabledTools`, `offeredTools`, and `extensions` whenever the request payload omits those fields
  (including saves from the general MCP settings form).
- Insert a `ChangeEvent` (`entityType: mcpConfiguration`) in the same JDBI transaction as the
  winning settings write so audit failure rolls back the configuration change; exclude
  `mcpConfiguration` from `EventSubscription` alert matching and require global `AUDIT_LOGS`
  permission to query its audit entries. Unchanged writes, rejected requests, and losing CAS
  attempts emit no event. Redact URI credentials, query strings, and fragments from `baseUrl`,
  `originHeaderUri`, and `allowedOrigins` (fully masking invalid URIs).

## Consequences

Every committed change to MCP server or tool access policy is validated and attributable in Audit
Logs without leaking URI tokens or credentials, separate saves from the general MCP settings form
and the MCP tool controls panel never overwrite each other, and generic `/v1/system/settings`
compatibility (`McpAvailabilityIT`) is preserved.
