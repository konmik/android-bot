# Task name
Remove subagent plugin

## Task description
Remove the subagent plugin from Pi.

## Details
- Remove `subagentExtension()` and its registration from `scripts/runtime/environment/durable.mjs`, along with any imports or helpers only used by it.
- Update `spec/feature/androidApp/agent-lifecycle.md` to remove the subagent reference if no longer applicable.
- Verify runtime and Android tests pass after removal.
