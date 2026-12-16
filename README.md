# Spring Debug Agent

An AI-powered debugging agent for Spring Boot applications with two integration modes:

- **Embedded mode** — Add one Maven dependency, configure an LLM key, and chat with your live application at `/agent` to inspect threads, memory, Spring beans, JMX MBeans, HTTP requests, metrics, and set runtime watch points — no external process, no agent attach, no IDE plugin required.
- **Javaagent mode** *(new in v0.9.0)* — Attach to **any** Spring Boot app with zero code changes: `java -javaagent:agent.jar -jar app.jar`. The agent runs on a separate port (default 9900) and never interferes with the host application.

> **131 diagnostic tools** across **78 inspectors** (120 visible by default; 11 mutating tools are hidden unless `DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true`) — the most comprehensive embedded debugging toolkit for the JVM.

## Why?

Traditional debugging tools (jstack, jmap, JConsole, Arthas) require separate processes, JVM attach permissions, or deep CLI knowledge. Spring Debug Agent puts an AI assistant *inside* your running app. It speaks natural language, understands Spring context, and can reason across multiple diagnostic signals to find root causes faster.

## Demo Videos

Automated recordings of real multi-turn AI debugging sessions (click to watch):

| Scenario | Description | Tools Showcased |
|----------|-------------|-----------------|
| Connection Pool Health | HikariCP stats + DB diagnostics | data_source, health, jpa_query_stats |
| REST API Discovery | Endpoint listing + runtime method invocation | http_endpoints, invoke_bean_method, cache_stats |
| Memory Leak Hunt | Heap histogram + GC + buffer analysis | memory, heap_histogram, trigger_gc, buffer_pool |
| Tasks & Logs | Scheduled tasks + live log capture | scheduled_tasks, recent_logs, search_logs, log_stats |
| Full System Audit | Deep dive across all subsystems | runtime_info, environment, metrics, CPU threads |
| Transaction Debug | Transaction status + rollback tracking | transaction_info, transaction_stats, rollback_history |
| API Smoke Test | Batch endpoint testing + coverage | test_endpoint_batch, endpoint_coverage, compare_endpoints |
| Security Audit | Security config + auth + sessions | security_config, authentication_info, session_info |
| SQL Deep Dive | Slow queries + connection leaks | active_sql_queries, slow_sql, detect_connection_leak |
| Redis Inspection | Server info + slowlog + key details | redis_info, redis_slowlog, redis_key_info |
| Resilience Health | Circuit breakers + retry + rate limits | circuit_breakers, retry_stats, rate_limiters |
| Profiling Hotspots | CPU + allocation sampling | cpu_hotspots, allocation_hotspots |
| DB Migration Status | Flyway history + pending migrations | db_migrations, pending_migrations |

> All recordings were captured automatically via Playwright. See `demo-record.js` to record your own.

## Add it with an AI coding agent

Paste the prompt below into your coding agent (Claude Code, Codex, Cursor, ggcode, Copilot, ...).
It is self-contained: the agent detects your framework, mounts the debug agent, keeps secrets in the
environment, verifies the build and reports back.

```text
Integrate the Spring Boot debug agent (dev.ggcode:spring-debug-agent) into this repository. Full docs: https://github.com/topcheer/spring-debug-agent#quick-start

Steps:
1. Detect the build tool (Maven or Gradle), the Spring Boot version and the configuration files (application.yml / application.properties).
2. Preferred - embedded mode: add the starter dependency dev.ggcode:spring-debug-agent with the latest release from Maven Central (https://github.com/topcheer/spring-debug-agent/releases). No code changes are needed: it auto-configures through Spring Boot.
3. Add the debug-agent.llm configuration: api-key: ${LLM_API_KEY}, base-url and model for an OpenAI-compatible endpoint (defaults: https://api.openai.com/v1 and gpt-4o). Keep the key in the environment.
4. If the project must not be modified (or for attaching to a running app), describe javaagent mode instead: download the fat JAR from https://github.com/topcheer/spring-debug-agent/releases/latest/download/spring-debug-agent-javaagent.jar and attach it with -javaagent:spring-debug-agent-javaagent.jar -Ddebug-agent.llm.api-key=... (separate port, default 9900). Do not add it to production startup scripts unless I ask.
Constraints:
- Configuration comes from environment variables only. Never hard-code keys and never commit secrets.
- Do not change application behaviour, existing routes or middleware order beyond mounting the agent.
- The agent has no authentication by default; that is only acceptable on localhost. Document debug-agent.api-key (DEBUG_AGENT_API_KEY) and debug-agent.enabled=false for any reachable environment and do not weaken either.
- Leave DEBUG_AGENT_ALLOW_MUTATING_TOOLS off: troubleshooting stays read-only unless I opt in.
- Leave the runtime switch alone unless I ask for it: debug-agent.runtime-toggle (DEBUG_AGENT_RUNTIME_TOGGLE) opts into the switch (com.debugagent.RuntimeSwitch.setEnabled(false) from the application, or a switch file at debug-agent.enabled-file / DEBUG_AGENT_ENABLED_FILE). The switch has no HTTP endpoint - do not add one.
Finish by running the project's build and tests, then report: the files you changed, the environment variables I must set (names only), and the chat UI URL.
```

## Quick Start

### Mode A: Embedded (Maven dependency)

Best for development and debugging — full Spring DI integration.

#### 1. Add the dependency (Maven)

```xml
<dependency>
    <groupId>dev.ggcode</groupId>
    <artifactId>spring-debug-agent</artifactId>
    <version>0.19.0</version>
</dependency>
```

#### 2. Configure your LLM

```yaml
debug-agent:
  enabled: true
  base-path: /agent
  llm:
    base-url: ${LLM_BASE_URL:https://api.openai.com/v1}    # any OpenAI-compatible endpoint
    api-key: ${LLM_API_KEY}
    model: ${LLM_MODEL:gpt-4o}
    temperature: 0.3
    max-tokens: 4096
    max-tool-rounds: 10
    timeout-seconds: 120
    max-retries: 3              # Auto-retry on 429/5xx with exponential backoff
    retry-base-delay-ms: 1000
    retry-max-delay-ms: 30000
```

#### 3. Run your app and open the chat UI

```bash
export LLM_API_KEY=sk-...        # required - the api-key line above reads it
mvn spring-boot:run              # or: java -jar target/your-app.jar
```

```
http://localhost:8080/agent
```

That's it. The agent auto-configures via Spring Boot Starter — no code changes needed.
Tools that need an optional library (Redis, Elasticsearch, ...) register only when that
library is on the classpath, so a minimal web app offers a subset of the tools listed below.

To use another OpenAI-compatible provider, change `base-url` and `model` in the YAML (for
example DeepSeek: `https://api.deepseek.com/v1` and `deepseek-chat`), or export
`LLM_BASE_URL` and `LLM_MODEL`.

#### Gradle

```groovy
implementation 'dev.ggcode:spring-debug-agent:0.19.0'
```

### Mode B: Javaagent (zero code changes)

Best for production debugging — attach to any Spring Boot app without modifying the codebase.

```bash
# Download the released javaagent JAR (attached to every GitHub release), or build it from source
curl -L -o spring-debug-agent-javaagent.jar \
  https://github.com/topcheer/spring-debug-agent/releases/download/v0.19.0/spring-debug-agent-javaagent.jar

java -javaagent:spring-debug-agent-javaagent.jar \
  -Ddebug-agent.llm.api-key=sk-your-key \
  -Ddebug-agent.llm.model=gpt-4o \
  -jar your-spring-boot-app.jar
```

Tested on **JDK 17 and JDK 27**: the agent captures the Spring context on both and no flag is needed. It
bundles ByteBuddy 1.18.17, which reads class files up to Java 28; on a JVM newer than that add
`-Dnet.bytebuddy.experimental=true` so that classes loaded after a watch point is set can still be instrumented
(a transformation failure of `SpringApplication` is reported on stderr as
`[spring-debug-agent] Spring context interceptor could not transform ...`; other types are not reported).

The agent starts on a **separate port** (default 9900) and never interferes with the host application:

- **Chat UI**: http://localhost:9900
- **Health**: http://localhost:9900/api/health

The agent's own HTTP server listens on **all interfaces** by default (container port
mappings rely on it). Protect it with `DEBUG_AGENT_API_KEY` (or `-Ddebug-agent.api-key=...`)
whenever that port is reachable from other machines, or keep it on loopback with
`-Ddebug-agent.host=127.0.0.1` (agent arg `host=127.0.0.1`, env `DEBUG_AGENT_HOST`).

Configuration via agent args, system properties, or env vars:

```bash
# Via agent args
java -javaagent:agent.jar=port=9900,api-key=sk-xxx,model=gpt-4o -jar app.jar

# Via system properties (recommended)
java -javaagent:agent.jar \
  -Ddebug-agent.llm.api-key=sk-xxx \
  -Ddebug-agent.port=9900 \
  -jar app.jar

# Via environment variables
LLM_API_KEY=sk-xxx java -javaagent:agent.jar -jar app.jar

# Using a non-OpenAI provider (e.g., DeepSeek)
java -javaagent:agent.jar \
  -Ddebug-agent.llm.base-url=https://api.deepseek.com/v1 \
  -Ddebug-agent.llm.api-key=sk-xxx \
  -Ddebug-agent.llm.model=deepseek-chat \
  -jar app.jar
```

> See [`javaagent/README.md`](javaagent/README.md) for full documentation on javaagent mode.

## Configuration

Every hardening property follows the same resolution order in both modes: the property if
set, otherwise the environment variable, otherwise the default. In **embedded** mode the
properties live under `debug-agent.*` (and Spring's relaxed binding also maps the env vars
directly); in **javaagent** mode use agent args (`-javaagent:agent.jar=agent-api-key=...`),
system properties (`-Ddebug-agent.api-key=...`) or the env vars.

| Property (`debug-agent.`) | Env var | Default | Description |
|---------------------------|---------|---------|-------------|
| `enabled` | `DEBUG_AGENT_ENABLED` | `true` | `false` disables the agent entirely (embedded: no endpoints are registered; javaagent: nothing is started) - unless `runtime-toggle` is on, see below |
| `runtime-toggle` | `DEBUG_AGENT_RUNTIME_TOGGLE` | `false` | Opt in to switching the agent on and off while it runs (`RuntimeSwitch.setEnabled`, or a switch file). Without it `enabled` is read once at start-up. Javaagent agent arg: `runtime-toggle=true` |
| `enabled-file` | `DEBUG_AGENT_ENABLED_FILE` | *(empty)* | With the runtime toggle on: a file polled once a second whose content (`true`/`false`, `1`/`0`, `yes`/`no`, `on`/`off`, `enabled`/`disabled`) is the agent's on/off state; a missing or unparsable file keeps the last state. Javaagent agent arg: `enabled-file=/etc/myapp/debug-agent.enabled` |
| `base-path` | — | `/agent` | Mount path of the embedded chat UI |
| `api-key` | `DEBUG_AGENT_API_KEY` | *(empty = no auth)* | When set, the chat UI and all `/api/*` endpoints require this key |
| `cors-origin` | `DEBUG_AGENT_CORS_ORIGIN` | `*` | `Access-Control-Allow-Origin`; with `api-key` set, `*` means same-origin only |
| `max-sessions` | `DEBUG_AGENT_MAX_SESSIONS` | `200` | In-memory session cap (least-recently-active evicted first); `0` = unlimited |
| `session-ttl-seconds` | `DEBUG_AGENT_SESSION_TTL_SECONDS` | `3600` | A session idle longer than this starts with fresh history; `0` = never |
| `max-history-messages` | `DEBUG_AGENT_MAX_HISTORY` | `100` | Stored messages per session (oldest whole rounds dropped at a user-message boundary); `0` = unlimited |
| `max-body-bytes` | `DEBUG_AGENT_MAX_BODY_BYTES` | `1048576` | Request body limit for POST endpoints (413 beyond) |
| `rate-limit-per-minute` | `DEBUG_AGENT_RATE_LIMIT` | `60` | `POST /api/chat` requests per client IP per minute (429 beyond); `0` = unlimited |
| `trusted-proxies` | `DEBUG_AGENT_TRUSTED_PROXIES` | *(empty = loopback & private ranges)* | Comma-separated extra proxy IPs or CIDRs trusted for `X-Forwarded-For` (default trusts loopback and RFC 1918 / IPv6 ULA & link-local peers only). As a javaagent agent arg use `;` (`trusted-proxies=203.0.113.10;198.51.100.0/24`) |
| `tool-timeout-seconds` | `DEBUG_AGENT_TOOL_TIMEOUT_SECONDS` | `30` | Per-tool execution timeout backstop in seconds (non-positive falls back to `30`). Heavy tools declare their own higher bound (`dump_heap`: 120s; `get_cpu_hotspots` / `get_allocation_hotspots`: 45s). Javaagent agent arg: `tool-timeout-seconds=30` |
| `tool-result-max-chars` | `DEBUG_AGENT_TOOL_RESULT_MAX_CHARS` | `12000` | Budget in characters for one serialized tool result. Integers clamp to `1000`..`100000`; unset, empty or non-integer values (floats included) give `12000`. Over the budget the result is trimmed by shape into valid JSON and marked `"truncated": true`. Javaagent agent arg: `tool-result-max-chars=12000` |
| `allow-mutating-tools` | `DEBUG_AGENT_ALLOW_MUTATING_TOOLS` | `false` | Opt in to tools that change state (watch points, `trigger_gc`, `dump_heap`, `evict_cache`, `invoke_bean_method`, `invoke_mbean_operation`, `invalidate_session`, `test_cassandra_query`). Off: hidden from the LLM and refused with a `disabled` error |
| `endpoint-allowed-hosts` | `DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS` | *(empty = loopback only)* | Comma-separated extra hostnames `compare_endpoints` may call besides loopback (exact, case-insensitive). As a javaagent agent arg use `;` (`endpoint-allowed-hosts=a;b`) because agent args are comma-tokenised |
| `metrics-interval-seconds` | `DEBUG_AGENT_METRICS_INTERVAL_SECONDS` | `10` | Seconds between flight-recorder samples for `get_metric_trends` / `get_metric_history` (720 samples kept = 2 h at the default); `0` disables metric history, any other value outside `1..3600` falls back to `10`. As a javaagent agent arg: `metrics-interval-seconds=5` |
| `llm.*` | `LLM_API_KEY`, `LLM_BASE_URL`, `LLM_MODEL` | — | LLM provider settings (see Quick Start) |
| `llm.max-tools-per-request` | `LLM_MAX_TOOLS_PER_REQUEST` | `0` | Offer at most N tool definitions per request: the first N in the alphabetical order of the tool names (read-only and mutating tools share the order). `0`: every visible tool. A context budget, not a permission: a tool outside the limit still runs when called by name and its answer carries a `note` (an object gets a `note` key; an array or scalar answer comes as `{"note": ..., "result": ...}`), trimmed results included. The start-up log, `/api/health` (`offeredToolCount`, `notOfferedToolCount`) and `get_runtime_info` (`tools`) say how many are offered. Javaagent agent arg: `max-tools-per-request=120`. With a small N the tools late in the alphabet (most `get_*`) are the ones not sent |

### Troubleshooting is read-only by default

Only read-only tools are offered to the model, in both the embedded and the javaagent mode. Mutating
tools — setting, removing and field watch points (they retransform bytecode), `trigger_gc`, `dump_heap`,
`evict_cache`, `invoke_bean_method`, `invoke_mbean_operation`, `invalidate_session` and
`test_cassandra_query` — are hidden from the tool list and refused with a `disabled` error until
`debug-agent.allow-mutating-tools=true` (`DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true`). Endpoint testing
(`test_endpoint`, `test_endpoint_auth`, `compare_endpoints`) still works for `GET`/`HEAD`/`OPTIONS`
and only targets the app's own `localhost` port; `compare_endpoints` additionally accepts caller-supplied
base URLs, so it sends only to loopback hosts or hosts listed in `debug-agent.endpoint-allowed-hosts`
(`DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS`). `test_endpoint_batch` only ever issues `GET`.

Starting without `DEBUG_AGENT_API_KEY` logs a one-line warning (once per JVM, via the app's logger);
it does not change behaviour.

### Client IP and trusted proxies

Per-IP rate limiting and request source-IP recording only trust `X-Forwarded-For` when the direct TCP
peer is a loopback/private address (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`,
`::1`, `fc00::/7`, `fe80::/10`) or matches `debug-agent.trusted-proxies` (`DEBUG_AGENT_TRUSTED_PROXIES`).
All other forwarding headers (`X-Real-IP`, `CF-Connecting-IP`, etc.) are ignored, and `X-Forwarded-For`
is walked from right to left skipping trusted proxies so spoofed left-hand entries cannot bypass rate limits.
When deployed behind a public reverse proxy or CDN, you **must** add the proxy's IP or CIDR to
`debug-agent.trusted-proxies` / `DEBUG_AGENT_TRUSTED_PROXIES`; otherwise every client is counted under
the proxy's address and shares a single rate-limit quota.

### Tool timeouts, parameter caps, and concurrency

- **Registry-wide timeout backstop**: Every tool call runs on a bounded daemon worker pool with a
  default 30s timeout (`debug-agent.tool-timeout-seconds` / `DEBUG_AGENT_TOOL_TIMEOUT_SECONDS`). An
  accepted tool call always starts running immediately on a worker slot, and calls above the bound
  are rejected immediately rather than queued behind stuck tools. A timed-out call returns
  `{"error": "tool '<name>' timed out after <N> seconds"}` without stalling the
  turn or leaking threads. Heavy tools declare their own upper bound (`dump_heap`: 120s;
  `get_cpu_hotspots` / `get_allocation_hotspots`: 45s).
- **In-tool I/O timeouts & host callbacks**: Network, database, directory, and Actuator health tools
  bound connect timeouts (3–5s) and read/operation timeouts (10s) internally (`test_tls_handshake`,
  `test_ldap_bind`, `search_ldap_directory`, `test_kerberos_login`, `test_data_source_connection`,
  `get_health_status`, `get_health_component_detail`, `test_endpoint*`, `compare_endpoints`, and
  Redis/Mongo/ZooKeeper/Nacos/S3/Vault/Cassandra/AMQP probes).
- **Clamped parameters, batch caps & cooldowns**: `test_endpoint_batch` probes at most 20 endpoints
  within a 20s total budget (10s max per request); `trigger_gc` clamps `wait_ms` to `0..10000` with a
  5s cooldown; `dump_heap` enforces a 30s cooldown; `get_heap_histogram` clamps `limit` to `1..200`
  with a 5s cooldown cache; `get_cpu_hotspots` / `get_allocation_hotspots` clamp `duration_seconds` to
  `1..30`; `dump_thread_stack` clamps `max_frames` to `1..100`; `search_ldap_directory` clamps
  `max_results` to `1..50`; `get_redis_slowlog` clamps `count` to `1..50`; Nacos/Mongo/S3 listing
  tools cap N+1 expansion within a 10s budget.
- **Concurrent read-only execution**: When the model requests multiple tool calls in a single turn,
  consecutive read-only calls run concurrently (up to 4 at a time) and their results are returned in
  the original call order. Mutating calls always run serially.
- **Tool result budget**: A serialized tool result is returned untouched while it fits the budget
  (`debug-agent.tool-result-max-chars` / `DEBUG_AGENT_TOOL_RESULT_MAX_CHARS`, default 12000
  characters; unset, empty or non-integer values give 12000, integers are clamped to 1000..100000).
  Over the budget it is trimmed by shape into valid JSON instead of being cut: arrays with more
  than 50 items keep the first 20 items (then 10, 5, 2 until it fits) and the object holding the
  array gains a `<field>_truncated` count, string values longer than 2000 characters are shortened
  with `… [truncated, total N chars]`, containers nested 7 levels or deeper become
  `[object, depth limit]`, and the top level carries `"truncated": true`. A top-level array
  becomes `{"items": [...], "items_truncated": N, "truncated": true}` and a top-level string
  becomes `{"result": "...", "truncated": true}`. If even that does not fit, the result is
  `{"error": "result too large", "chars": N, "preview": "..."}`. The budget is measured on the
  final string after secret redaction, in characters (UTF-16 units), and a character is never split.

> **Upgrade note (breaking):** before this change the mutating tools above were
available by default. After upgrading they are hidden from the model and refused
with a `disabled` error; calls with `POST`/`PUT`/`PATCH`/`DELETE` through the
endpoint-testing tools are refused in the same way. Set
`DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true` to restore the previous behaviour.

> **Upgrade note (0.11.2):** embedded mode resolves `debug-agent.llm.*` as
property -> `LLM_BASE_URL` / `LLM_MODEL` / `LLM_API_KEY` environment variable -> default,
so those variables now apply when the YAML leaves a setting out. Tool results are
sent to the provider with the OpenAI field names (`tool_calls`, `tool_call_id`).

### Switching the agent on and off at runtime

`debug-agent.enabled` (`DEBUG_AGENT_ENABLED`) is read once, at start-up. To switch a running process, opt in explicitly:

```bash
export DEBUG_AGENT_RUNTIME_TOGGLE=true
export DEBUG_AGENT_ENABLED_FILE=/etc/myapp/debug-agent.enabled   # optional
```

```yaml
debug-agent:
  runtime-toggle: true
  enabled-file: /etc/myapp/debug-agent.enabled   # optional
```

In javaagent mode the same two settings come as agent args
(`-javaagent:agent.jar=runtime-toggle=true,enabled-file=/etc/myapp/debug-agent.enabled`), as
`-Ddebug-agent.runtime-toggle=true` / `-Ddebug-agent.enabled-file=...`, or as the env vars above.

With the opt-in the agent has a process-wide on/off gate with two sources:

- **Switch file** - polled once a second. Content is `true`/`false` (also `1`/`0`,
  `yes`/`no`, `on`/`off`, `enabled`/`disabled`); a missing or unparsable file keeps the
  last state. The file also decides the initial state, so create it with `false` before
  starting to start switched off. In a container, mount it from a ConfigMap or run
  `kubectl exec <pod> -- sh -c 'echo false > /etc/myapp/debug-agent.enabled'`.
- **From the application** - `com.debugagent.RuntimeSwitch.setEnabled(false)` / `RuntimeSwitch.isEnabled()`
  (static; the embedded auto-configuration also registers a `RuntimeSwitch` bean for injection).
  `setEnabled` reports whether it had an effect; the result stays until the file content
  changes. Use it to wire the switch to your own admin UI or config centre - authentication
  is then the host's job.

While the agent is switched off every agent endpoint answers 404 - before CORS, auth and
rate limiting, so nothing of the agent is visible - and the flight recorder pauses (its
history is kept for when the agent is switched back on). A request that already passed the
gate, such as a streaming answer, finishes. Sessions, history and the ring buffers are kept.
The two modes differ only in who produces the 404:

- **Embedded** - the agent's filter steps aside and its controller mappings decline, so the request
  travels through your application's own filter chain and your application answers the same 404 it
  answers for any unknown path (through its `/error` handling). `OPTIONS` requests (preflights
  included) get a bare 404 from the agent's filter instead, because Spring MVC's default resource
  handler would otherwise answer every `OPTIONS` with 200. The request body is not even looked
  at while switched off: a malformed or empty body, which the agent refuses with 400 while it is
  open, gets the same 404 as any other request.
- **Javaagent** - the agent's own HTTP server answers `404` on its port.

`debug-agent.enabled=false` stays a hard-off: without the toggle nothing is created (javaagent:
nothing is started) and `RuntimeSwitch.setEnabled(true)` returns `false`. With `runtime-toggle=true`
alongside it the components are created behind a gate that starts closed and cannot be opened from
inside the process (javaagent: the server starts and answers 404). Without `DEBUG_AGENT_RUNTIME_TOGGLE`
the switch is inert as well (`setEnabled` returns `false` and changes nothing). There is
deliberately no HTTP endpoint for the switch: a switched-off agent must offer nothing to probe.

### Security in production

By default the agent has **no authentication** and allows any origin — fine on a
developer laptop, not on a reachable port. Before exposing it (in either mode):

```yaml
debug-agent:
  api-key: ${DEBUG_AGENT_API_KEY}   # required on the UI page and every /api/* request
  cors-origin: "*"                  # with a key set, "*" = same-origin only
```

```bash
export DEBUG_AGENT_API_KEY=$(openssl rand -hex 32)   # embedded and javaagent modes alike
export DEBUG_AGENT_ENABLED=false                     # or switch it off entirely in prod

# javaagent mode, alternatively:
java -javaagent:spring-debug-agent-javaagent.jar=agent-api-key="$DEBUG_AGENT_API_KEY" -jar app.jar
java -Ddebug-agent.api-key="$DEBUG_AGENT_API_KEY" -javaagent:spring-debug-agent-javaagent.jar -jar app.jar
```

With a key set, present it as `Authorization: Bearer <key>`, `X-API-Key: <key>`, or open
the UI as `/agent?api_key=<key>` (javaagent mode: `http://localhost:9900/?api_key=<key>`);
the page then sends it as a Bearer header. CORS becomes same-origin only unless
`debug-agent.cors-origin` names an explicit origin. `POST /api/chat` is rate-limited per
client IP (first `X-Forwarded-For` hop when behind a proxy — only trust it behind one you
control), request bodies are capped at 1 MiB, and the in-memory session table is bounded.
In javaagent mode note that `api-key=` (agent args) / `debug-agent.llm.api-key` is the
**LLM** key; `agent-api-key=` / `debug-agent.api-key` / `DEBUG_AGENT_API_KEY` protects the
agent's own HTTP endpoints.

## Supported LLM Providers

Any endpoint that implements the OpenAI `/v1/chat/completions` API:

| Provider | base-url | Models |
|----------|----------|--------|
| OpenAI | `https://api.openai.com/v1` | gpt-4o, gpt-4o-mini, etc. |
| ZhipuAI (GLM) | `https://open.bigmodel.cn/api/paas/v4` | glm-4, glm-4.6, glm-5.2 |
| DeepSeek | `https://api.deepseek.com/v1` | deepseek-chat, deepseek-coder |
| Moonshot | `https://api.moonshot.cn/v1` | moonshot-v1-128k |
| Ollama (local) | `http://localhost:11434/v1` | llama3, qwen2, mistral |
| vLLM | `http://localhost:8000/v1` | Any hosted model |

---

## Diagnostic Tools (131 total)

Each tool's description is one sentence that says what comes back (at most 160 bytes), each parameter
description at most 80 bytes; limits, preconditions and the "nothing to report" answers live in the parameter
descriptions or in the answer's `message`, not in the description. The **Details** column of each table keeps the
finer points that used to be second sentences. What is sent to the model per turn - the 120 visible tools - is
**43,100 bytes** (budget 85,000, measured with the formula of `docs/design/probes/m8/check.py`; pinned by
`ToolDefinitionSizeTest` together with the two per-definition caps and `ReadmeToolTableTest`, which checks that
these tables name exactly the registered tools). A host that can take fewer definitions sets
`debug-agent.llm.max-tools-per-request` (javaagent: `max-tools-per-request=`): the first N tool names in
alphabetical order are sent, the rest stay callable by name.

**Merged tools.** Tools that were slices of one data source are one tool with a `view` parameter
(`get_beans(view=details)`, `get_requests(view=slow)`, ...): the slice tools' parameters are the merged tool's
parameters (a parameter of some views only says `view=a, b only`), every view answers with exactly what the
slice tool answered, and `view` omitted is the overview slice. The old slice tools are not offered to the
model any more; calling one by its old name answers `... is now <tool> with view=<view>` until 0.20.0. The
tables below map each view to the old tool (63 merged tools replace 215 slice tools). With the mutating
gate open 131 tools are registered (120 read-only and 11 mutating); a model service whose tool limit is
below that (128 for some) sets `max-tools-per-request`, which sends the first names in alphabetical order.

### Snapshots, deployment and recent errors (`SnapshotInspector`, `DeploymentInspector`, `CpuProfileInspector`, `RecentErrorsInspector` — 12 tools)

| Tool | Description | Details |
|---|---|---|
| `take_snapshot` | Take a memory snapshot (heap, pools, class loading, GC counts) to compare later. | Kept in the agent's memory: the last 20. `memory_pools` (count, used and max bytes) and `class_loading` (loaded, unloaded) are the Spring platform keys. |
| `list_snapshots` | The memory snapshots taken so far: id, time, label and the metrics each holds. | `metric_keys` names what `compare_snapshots` can compare. |
| `compare_snapshots` | Compare two memory snapshots: which metrics changed, by how much. | Omitted ids: the latest two; fewer than two exist: `message`. |
| `take_heap_snapshot` | Take a class histogram (instances and bytes per type) to compare later. | HotSpot's `gcClassHistogram -all` through the DiagnosticCommand MBean: `-all` does not force a garbage collection (without it the call collects), so `gc_forced` is always false; type names come without their module suffix so the same type compares equal across JDKs; `tool_cpu_ms` is on the answer; the 300 largest types are kept, the last 10 histograms in memory. Without HotSpot: `available: false` + `reason`. |
| `compare_heap_snapshots` | Compare two class histograms: which types grew or shrank, by how much. | Omitted ids: the latest two. |
| `get_leak_candidates` | Types whose instance count grew in every period between the histograms: leak candidates. | `consistency` is the number of periods that grew; fewer than two histograms: `message`. |
| `get_disk_usage` | Disk space of a path (default: the working directory): total, free, used percent. | `file_store` name and type; a path that cannot be read: `available: false` + `reason`. The JVM's first lookup runs in the background at start-up (it can take seconds on a loaded machine); a call before it ended answers `available: false` + `reason` instead of waiting. |
| `get_build_info` | What runs here: the Java runtime, this agent's version, the Spring Boot version. | `build_time` and `git_commit` need `build-info` / `git.properties` in the application, else `null`. |
| `get_deployment_info` | Deployment facts: hostname, pid, uptime, container, environment, user, directory. | `container_type` is docker, podman or kubernetes when the usual marks are present; `environment` is the active profiles, else `ENVIRONMENT`/`SPRING_PROFILES_ACTIVE`, else `unknown`. |
| `start_cpu_profile` | Start sampling the CPU use of every thread in the background; returns at once. | One profile at a time: `already_running` keeps the running one. Samples every 100 ms. |
| `stop_cpu_profile` | Stop the CPU profile (or read the last finished one) and return the top functions. | `self_ms` is the top frame, `total_ms` counts every sample the function appears in; `calls` is `null` (sampling cannot count calls). |
| `get_recent_errors` | The last uncaught exceptions of this process, newest first: message, thread, top of the stack. | The buffer holds 500. Sources: `uncaught_exception` always (the default handler, chained to the one that was there); `servlet` in embedded mode only (the agent's lowest-precedence filter). |

### JVM Diagnostics (`JvmInspector` — 9 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_thread_summary` | A summary of all thread states. | Returns counts of RUNNABLE, BLOCKED, WAITING, TIMED_WAITING, etc. |
| `get_threads` | Threads of the JVM; view selects the slice. | view=dump: `get_thread_dump`; view=contention: `get_thread_contention`; view=cpu: `get_cpu_consuming_threads` |
| `detect_deadlocks` | Deadlocked threads from the JVM's lock graph, and the threads blocked on a lock now with the owner. | — |
| `get_memory` | Memory of the JVM by pool and buffer pool; view selects the slice. | view=summary: `get_memory_summary`; view=pools: `get_memory_pool_details`; view=buffers: `get_buffer_pool_stats`; view=managers: `get_memory_manager_stats`. Tracks direct memory usage which is not visible in normal heap stats and is a common source of memory leaks. |
| `get_gc_stats` | GC collections and stop time, summed and per collector, and the live heap size. | — |
| `get_runtime_info` | JVM runtime: Java version, JVM name, vendor, uptime, loaded classes and processors. | — |
| `get_heap_histogram` | Heap histogram: object count and estimated size per class. | Uses com.sun.management的热点 API or falls back to instrumentation estimate. |
| `get_system` | The process and its system properties; view selects the slice. | view=process: `get_process_info`; view=properties: `get_system_properties` |
| `get_deadlock_graph` | Threads in deadlocks and the locks they hold or wait for; view selects the slice. | view=graph: `get_deadlock_graph`; view=lock_owners: `get_lock_owners`. If deadlocks are detected, shows the exact cycle of threads blocking each other. Returns a graph of lock dependencies. |

### Memory & Compilation (`CompilationInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_compilation_stats` | JIT compilation statistics: total compilation time, number of compilations, compiler name, and whether compilation is monitoring-supported. | — |

### JMX MBean Browser (`MBeanInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_mbeans` | MBeans and their attributes; view selects the slice. | view=list: `list_mbeans`; view=attributes: `get_mbean_attributes`; view=value: `get_mbean_attribute`. Returns ObjectName, description, and attribute count. Use list_mbeans first to find the ObjectName. Returns attribute name, type, and current value. Faster than get_mbean_attributes when you know exactly what you need. |
| `invoke_mbean_operation` | Invoke an operation on a JMX MBean. | Use list_mbeans to discover available operations. Parameters are passed as a JSON array of strings. |

> Covers Tomcat, HikariCP, Hibernate, Logback, JVM internals — anything registered in the platform MBean server.

### Spring Core (`SpringInspector` — 5 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_beans` | Beans of the context and their wiring; view selects the slice. | view=all: `get_all_beans`; view=details: `get_bean_details`; view=dependencies: `get_bean_dependencies`; view=annotations: `get_bean_annotations`; view=methods: `get_bean_methods`; view=creation_order: `get_bean_creation_order`; view=lazy: `get_lazy_beans`; view=circular: `get_circular_references`; view=proxies: `get_proxy_beans`. Returns bean name, type, and scope. Optional filter by type name. Beans are listed in the order they were defined in the BeanDefinition registry. Traverses bean dependency graph and reports any cycles found. |
| `get_active_profiles` | Active Spring profiles and all defined profiles. | — |
| `get_context_info` | The Spring ApplicationContext: startup date, bean count, parent, and the running mode. | — |
| `get_config` | Configuration properties of the environment; view selects the slice. | view=properties: `get_environment_properties`; view=property: `get_property`; view=search: `search_properties`; view=report: `get_configuration_properties_report`; view=diff: `get_environment_diff`. More detailed than get_property. Works with application.yml, environment variables, and command-line args. Returns all matching property keys and values (sensitive values masked). Compares configuration sources (application.yml, env vars, command-line args). |
| `get_config_snapshot` | Every configuration property of every property source in one table, secrets masked. | `configs` maps source name to its values (sensitive keys masked, `masked_count` counts them), `property_sources` lists name, type and entry count; a source with more than 200 entries is cut (`truncated`); `source` asks for one source. |

### Runtime Watch Points (`WatchPointManager` — 6 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `search_loaded_classes` | Search for loaded classes by name pattern. | — |
| `add_watch_point` | Set a watch point (virtual breakpoint) on a method. | When the method is called, its arguments, return value, and timing will be captured automatically. After setting this, ask the user to trigger the method, then use get_watch_results to see captured data. |
| `get_watch_points` | Watch points and the calls they recorded; view selects the slice. | view=list: `list_watch_points`; view=results: `get_watch_results`. Returns the arguments, return value, and timing for each call that was made after the watch point was set. |
| `remove_watch_point` | Remove a watch point. | The method will no longer be monitored. |
| `add_field_watch_point` | A specific field on a bean for value changes. | Each time the field value changes, the old value, new value, thread, and timestamp are captured. |
| `get_bean_field_value` | Current value of a specific field on a Spring bean. | — |

Watch points use **ByteBuddy** runtime bytecode instrumentation — no restart needed. Set a watch point on any loaded method, trigger the code path, and inspect what arguments were passed and what was returned. Setting and removing watch points is gated behind `debug-agent.allow-mutating-tools` (see [Troubleshooting is read-only by default](#troubleshooting-is-read-only-by-default)); reading results and listing watch points is not.

### Web & HTTP (`WebInspector` + `RequestInspector` — 4 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `invoke_bean_method` | Invoke a method on a Spring bean by name. | Parameters are passed as a JSON array string matching method signature. |
| `get_web` | Spring MVC: filter chains, HTTP endpoints. | view=filters: `get_filter_chains`; view=endpoints: `get_http_endpoints`. Returns HTTP method, URL path, controller class, and method name. |
| `get_requests` | HTTP requests served by this process; view selects the slice. | view=recent: `get_recent_requests`; view=slow: `get_slow_requests`; view=errors: `get_error_requests`; view=active: `get_active_requests`; view=stats: `get_request_stats`. Sorted by duration descending. Long-lived entries point at stuck handlers or slow downstream calls. |
| `get_request_by_path` | Search HTTP request history by exact or partial path match. | Returns all matching requests with full details including headers and exception traces. |

Prerequisite: the in-flight table lives in `RequestCaptureFilter`. Embedded mode tracks requests automatically once that filter is a bean in the application context (register it with a `FilterRegistrationBean`, or component-scan `com.debugagent`); without it only handlers wrapped with the begin API below are tracked.

Requests served through the servlet filter chain are tracked automatically. Wrap any other handler (a gRPC service, a WebSocket message, a scheduled job) with the begin API so it shows up in `get_active_requests` and in the ring buffer with its real duration:

```java
import com.debugagent.inspector.RequestCaptureFilter;

RequestCaptureFilter.RequestEnd end = RequestCaptureFilter.beginRequest(request.getMethod(), path, clientIp);
int status;
try {
    status = handle(request);
} finally {
    end.end(status); // removes the in-flight entry and records the request; safe to call twice
}
```

### CORS (`CorsInspector` — 1 tool)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_cors_config` | CORS policy in effect: allowed origins, methods, headers, credentials and max age, and where it was read from. | — |


### Metrics (`MetricsInspector` — 1 tools)
*Requires Micrometer on classpath (included with Spring Boot Actuator)*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_metrics` | Micrometer meters, values, history and trends; view selects the slice. | view=list: `get_metrics_list`; view=registries: `get_meter_registries`; view=value: `get_metric_value`; view=trends: `get_metric_trends`; view=history: `get_metric_history`. Returns meter name, type, and tags. For gauges returns value, for counters returns count, for timers returns count/total/max. One call shows what is abnormal before drilling in with get_metric_history. Trends need a few minutes of samples after the agent was mounted. |

### Spring Events (`EventInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_events` | Spring application events: recent events, listeners. | view=recent: `get_recent_events`; view=listeners: `get_event_listeners` |

### Spring Transactions (`TransactionInspector` — 1 tools)
*Requires spring-tx on classpath (included with Spring Boot Data JPA, etc.)*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_transactions` | Spring transactions of this process; view selects the slice. The history records only transactions that were active while a tool call ran. | view=recent: `get_recent_transactions`; view=slow: `get_slow_transactions`; view=stats: `get_transaction_stats`; view=rollbacks: `get_rollback_history`; view=info: `get_transaction_info`. Each entry shows transaction name, result (COMMIT/ROLLBACK), duration, and optional error. Requires transactions to have been executed. |

### Outbound HTTP Tracking (`RestClientInspector` — 1 tools)
*Requires Spring RestTemplate on classpath*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_outbound_requests` | HTTP requests this process sent; view selects the slice. Captured from RestTemplate beans only; RestClient and WebClient calls are not captured. | view=recent: `get_outbound_requests`; view=slow: `get_slow_outbound_requests`; view=errors: `get_outbound_errors`; view=stats: `get_outbound_request_stats`. Requires RestTemplate to be in use. |

### Active API Probing (`EndpointTestInspector` — 5 tools)
*Requires Spring MVC on classpath*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `test_endpoint` | Result of calling an API endpoint over the internal HTTP loopback: status, body preview, time. | — |
| `test_endpoint_batch` | Status, duration and success of every GET endpoint, called once. | Calls each GET endpoint and reports status, duration, and whether it succeeded. |
| `test_endpoint_auth` | Result of calling an API endpoint with custom authentication headers: status, body preview, time. | — |
| `compare_endpoints` | Compare one endpoint's responses on two hosts or ports (A/B, canary, staging vs production). | — |
| `get_endpoint_coverage` | Endpoint coverage report: which API endpoints have been called and which never. | never called. Requires request tracking data. |

> The port-probe tools only ever call the application's own `localhost` port and require `path` to
> start with `/`, so a path cannot redirect the request to another host.

### Log Analysis (`LogInspector` — 4 tools)
*Requires Logback on classpath (included with Spring Boot)*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_recent_logs` | Recent log entries from memory, newest first, filtered by level, logger, text and age. | — |
| `get_logs` | Log events of this process; view selects the slice. | view=search: `search_logs`; view=stats: `get_log_stats`. Searches message and exception text. Returns matching entries with context. |
| `set_log_level` | Set the level of one logger at runtime (root = the root logger). | **Mutating** (the gate applies). Through Spring Boot's `LoggingSystem`: `logging_system` is logback, log4j2 or jdk; `supported_levels` lists what it takes; `effective_level` is the level in effect afterwards (Logback). |
| `get_error_patterns` | Error patterns from the captured logs and uncaught exceptions: the same error, how often. | Numbers, uuids and quoted strings become placeholders so one error at another time is one pattern; `source` names what was read (`log-capture`, `uncaught-exceptions`), `sample_stacktrace` is one stack of the buffer. |

### Data Source (`DataSourceInspector` — 3 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_data_source` | JDBC data sources, their SQL and their pools; view selects the slice. | view=info: `get_data_source_info`; view=tables: `list_database_tables`; view=active_sql: `get_active_sql_queries`; view=slow_sql: `get_slow_sql`; view=leaks: `detect_connection_leak`. Supports HikariCP, Tomcat DBCP2, and generic pools. Requires Hibernate generate_statistics=true. |
| `test_data_source_connection` | Result of a SELECT 1 on each DataSource bean: latency and status. | Returns latency in milliseconds and connection status for each DataSource bean. |
| `get_pool_wait_stats` | How long requests waited for a connection per pool: waits, average, max, timeouts, waiting now. | From micrometer's `hikaricp.connections.acquire` timer per Hikari pool (`metric_source`): `sample_count`, `wait_count`, `avg_wait_ms`, `max_wait_ms`; `threads_waiting` from the pool bean; minimum and p95 are `null` unless micrometer percentiles are configured; a pool without timed acquisitions says so in its own `message`. |

### Health (`HealthInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_health_status` | Application health status from Spring Boot Actuator (database, disk, ping, custom health indicators). | Returns component health and overall status. |
| `get_health_component_detail` | Result of one registered health check by name: status, latency and details. | — |

### Scheduled & Async Tasks (`TaskInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_scheduling` | Scheduled and asynchronous tasks; view selects the slice. | view=tasks: `get_scheduled_tasks`; view=async: `get_async_task_info`. Monitors ThreadPoolTaskExecutor and Java ExecutorService beans. |
| `get_job_history` | Recent runs of the @Scheduled tasks: when each ran, how long, whether it succeeded. | Embedded mode: a recording decorator around the application's `TaskScheduler` beans (their names in `scheduler`) keeps the last 500 runs per task (start, duration, status, error); a job is `Class.method` for `@Scheduled` methods and `anonymous-N` (one number per task object, stable across calls) for tasks submitted in code; javaagent mode: `reason` says the scheduler was in use before the agent arrived, `available` and `registered` still list the tasks. Without `job_name` each job keeps its 5 newest runs, with it up to `limit` (50); the answer stays under 12,000 characters by itself - fewer entries, then shorter errors, then fewer jobs (`job_count` is always the real number, `jobs_shown` when cut). |

### Caching (`CacheInspector` — 3 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `evict_cache` | Evict all entries from a cache, or clear a specific key. | — |
| `get_cache` | Caches and their statistics; view selects the slice. | view=config: `get_cache_config`; view=stats: `get_cache_stats`. Supports Caffeine, ConcurrentMapCache, and other Spring CacheManager implementations. |
| `get_cache_keys` | Keys of one Spring cache, by prefix: what a cache holds before clearing it. | Caffeine and concurrent-map caches list their keys (`cache_type`); a Redis cache cannot (`available: false` + `reason`); an unknown cache name: `error` with the names that exist. |

### JPA / Hibernate (`JpaInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_jpa` | JPA: entities, repositories, query statistics. | view=entities: `get_jpa_entities`; view=repositories: `get_jpa_repositories`; view=query_stats: `get_jpa_query_stats`. Uses Hibernate Metamodel to introspect entities. Uses Spring Data's RepositoryInformation. Requires Hibernate statistics enabled. |

### Feature Flags & Auto-Configuration (`FeatureFlagInspector` — 3 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_feature_flags` | Spring Boot auto-configuration outcomes: which @Conditional features passed or failed and why. | — |
| `search_auto_configurations` | Search auto-configuration classes by keyword. | Returns match status, reasons, and conditions. |
| `evaluate_flag` | Evaluate one feature flag with the application's flag library: enabled or not, and why. | `provider` is ff4j (an `FF4j` bean), togglz (a `FeatureManager` bean) or openfeature (`OpenFeatureAPI`); none present: `available: false` + `reason` naming the three. `reason` says what was evaluated. |

### Spring Security (`SecurityInspector` — 1 tools)
*Requires Spring Security on classpath*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_security` | Spring Security: authentication, config, events, HTTP sessions. | view=authentication: `get_authentication_info`; view=config: `get_security_config`; view=events: `get_security_events`; view=sessions: `get_session_info` |

### HTTP Session Management (`HttpSessionInspector` — 2 tools)
*Requires Servlet API*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_http_sessions` | HTTP sessions and their attributes; view selects the slice. | view=list: `get_http_sessions`; view=attributes: `get_session_attributes`. Sensitive values are redacted and session IDs are returned as SHA-256 prefixes. |
| `invalidate_session` | Invalidate (destroy) an HTTP session by ID or hashed session ID. | All session attributes will be removed. |

### Redis Diagnostics (`RedisInspector` — 3 tools)
*Requires Spring Data Redis*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_redis` | Redis: server info, one key, slow log. | view=info: `get_redis_info`; view=key: `get_redis_key_info`; view=slowlog: `get_redis_slowlog` |
| `get_redis_latency` | Redis round-trip time per client: PING N times, minimum, average and maximum. | Per `RedisConnectionFactory` bean; 2 s per PING, 10 s for the whole measurement (`budget_exceeded`); `client_library` is lettuce or jedis. |
| `get_redis_pool_stats` | Connection pool of each Redis client: active, idle, waiting, hits, misses, timeouts. | Jedis reads its pool; Lettuce shares one connection, so `pool_type: none` and the counters are `null` (they are not exposed by the clients either way). |

### Messaging (`MessagingInspector` — 1 tools)
*Requires Spring Kafka or Spring AMQP*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_messaging` | Queues, consumers and dead-letter queues; view selects the slice. | view=kafka_consumers: `get_kafka_consumers`; view=queues: `get_queue_info`; view=dead_letter_queues: `get_dead_letter_queues`. For RabbitMQ, shows queue depths and consumer counts. |

### Resilience (`ResilienceInspector` — 1 tools)
*Requires Resilience4j*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_resilience` | Resilience4j: circuit breakers, rate limiters and their statistics, retries. | view=circuit_breakers: `get_circuit_breakers`; view=rate_limiters: `get_rate_limiters`; view=rate_limit_stats: `get_rate_limit_stats`; view=retry_stats: `get_retry_stats` |

### CPU & Memory Profiling (`ProfilingInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_cpu_hotspots` | Sample CPU hotspots: capture thread stack traces over a brief interval and identify methods consuming the most CPU time. | Returns top hot methods by sample frequency. |
| `get_allocation_hotspots` | Sample memory allocation hotspots: identify which methods allocate the most objects. | Uses ThreadMXBean allocated bytes tracking. |

### Allocation profile, thread changes and virtual thread pinning (`AllocProfileInspector`, `ThreadDiffInspector`, `PinnedThreadsInspector` — 3 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_alloc_profile` | Where the process allocates over a window. | The agent's own allocation stays out unless include_agent. |
| `diff_threads` | Threads that appeared or ended since the previous call, and how long each blocked thread was blocked in between; no stack traces. | The first call takes the snapshot. |
| `get_pinned_threads` | Virtual threads that pinned their carrier in a window (JFR jdk.VirtualThreadPinned): thread, carrier, duration, reason, frame. | Java 21+; empty when none pinned. |

### Reactive / WebFlux (`ReactiveInspector` — 1 tools)
*Requires Project Reactor*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_reactive` | Reactor: event loops and reactive streams. | view=event_loops: `get_event_loop_status`; view=streams: `get_reactive_streams` |

### Database Migrations (`MigrationInspector` — 1 tools)
*Requires Flyway or Liquibase*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_migrations` | Database migrations; view selects the slice. | view=all: `get_db_migrations`; view=pending: `get_pending_migrations` |

### Spring Cloud (`CloudInspector` — 1 tools)
*Requires Spring Cloud*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_cloud` | Spring Cloud: config server status, service discovery, circuit breakers. | view=config_server: `get_config_server_status`; view=discovery: `get_service_discovery`; view=circuit_breakers: `get_cloud_circuit_breakers`. Works with Eureka, Consul, and Zookeeper. |

### Spring Cloud Gateway (`GatewayInspector` — 1 tools)

*Requires Spring Cloud Gateway*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_gateway` | Spring Cloud Gateway: routes, global filters, discovery config, actuator info. | view=routes: `get_gateway_routes`; view=global_filters: `get_gateway_global_filters`; view=discovery: `get_gateway_discovery_config`; view=actuator: `get_gateway_actuator_info` |

### Distributed Tracing (`TracingInspector` — 1 tools)
*Requires Micrometer Tracing or OpenTelemetry*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_traces` | Spans of the configured tracer; view selects the slice. | view=recent: `get_recent_spans`; view=slow: `get_slow_spans`; view=info: `get_trace_info`; view=dependencies: `get_trace_dependencies`. Each span includes traceId, spanId, name, duration, and status. Pass a limit to truncate the result. Reports tracer type, configured exporter, and sampling configuration. Useful to verify tracing is wired correctly. Each entry shows a source service, target service, and the span count that flowed between them. |

### MongoDB (`MongoDbInspector` — 1 tools)
*Requires Spring Data MongoDB*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_mongodb` | MongoDB: server info, collections, indexes, slow queries. | view=info: `get_mongo_info`; view=collections: `get_mongo_collections`; view=indexes: `get_mongo_indexes`; view=slow_queries: `get_mongo_slow_queries`. Each entry includes namespace, operation, duration, and client. |

### Elasticsearch (`ElasticsearchInspector` — 1 tools)
*Requires Spring Data Elasticsearch*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_elasticsearch` | Elasticsearch: cluster health, indices, slow queries. | view=cluster_health: `get_es_cluster_health`; view=indices: `get_es_indices`; view=slow_queries: `get_es_slow_queries` |

### gRPC (`GrpcInspector` — 1 tools)
*Requires gRPC*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_grpc` | gRPC: channels, services, call statistics. | view=channels: `get_grpc_channels`; view=services: `get_grpc_services`; view=call_stats: `get_grpc_call_stats`. Reports target authority, state, and shutdown status. Reports service name and method count. Pass a method name to filter. |

### WebSocket (`WebSocketInspector` — 2 tools)
*Requires Spring WebSocket*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_websocket` | WebSocket: sessions, messages, statistics. | view=sessions: `get_websocket_sessions`; view=messages: `get_websocket_messages`; view=stats: `get_websocket_stats`. Each entry shows session ID, URI, remote address, and creation time. Combines registry-maintained sessions with live sessions obtained from Spring handlers. If sessionId is empty, returns a per-session message count summary instead. |
| `get_ws_rooms` | STOMP rooms of this server: subscriptions per destination and how many users hold them. | A room is a STOMP subscription destination, read from the simple broker's subscription registry (anonymous and logged-in subscribers alike); `member_count` is the distinct sessions subscribed. With an external broker (`StompBrokerRelayMessageHandler`) or no STOMP endpoint at all: `available: false` + `reason`. |

### Spring Batch (`BatchInspector` — 1 tools)
*Requires Spring Batch*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_batch` | Spring Batch: jobs, executions, step statistics, failures. | view=jobs: `get_batch_jobs`; view=executions: `get_batch_job_executions`; view=step_stats: `get_batch_step_stats`; view=failures: `get_batch_failures`. Inspects Job beans plus JobRegistry / JobRepository when available. |

### OAuth2 Authorization Server (`OAuth2Inspector` — 2 tools)
*Requires Spring Authorization Server*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_authorization_server_config` | Spring Authorization Server configuration: issuer URL, token endpoints, supported grant types, and token formats. | Returns presence info when the authorization server is not configured. |
| `get_oauth2` | OAuth2 authorization server: clients, consents, tokens. | view=clients: `get_oauth2clients`; view=consents: `get_oauth2consents`; view=tokens: `get_oauth2tokens`. Inspects RegisteredClientRepository beans. Inspects OAuth2AuthorizationConsentService when present. In-memory stores may not support full enumeration. |

### Thread Pool Monitoring (`ThreadPoolInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_thread_pools` | Executor thread pools; view selects the slice. | view=list: `get_thread_pools`; view=stats: `get_thread_pool_stats`; view=rejected: `get_rejected_tasks`. Wraps each pool's RejectedExecutionHandler on first call so counts accumulate from then on. |

### Spring Modulith (`ModulithInspector` — 2 tools)
*Requires Spring Modulith*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_modulith` | Spring Modulith: modules and their dependency graph. | view=modules: `get_modules`; view=dependencies: `get_module_dependencies`. Returns a note when Modulith is not on the classpath. |
| `verify_module_boundaries` | Spring Modulith boundary verification: every violation with the offending dependency. | — |

### Quartz Scheduler (`QuartzInspector` — 1 tools)
*Requires Quartz*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_quartz` | Quartz: jobs, triggers, job history. | view=jobs: `get_quartz_jobs`; view=triggers: `get_quartz_triggers`; view=history: `get_quartz_job_history`. Captured via an internal JobListener installed on first call. |

### Object Storage (`ObjectStorageInspector` — 1 tools)
*Requires AWS S3 SDK or MinIO*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_s3` | Object storage: buckets, object metadata. | view=buckets: `get_s3buckets`; view=objects: `get_s3object_info` |

### Vault Secrets (`VaultInspector` — 1 tools)
*Requires Spring Vault*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_secrets` | Vault: secret engines, secret metadata. | view=engines: `get_secret_engines`; view=metadata: `get_secret_metadata`. Works with versioned KV mounts. |

### Distributed Cache (`DistributedCacheInspector` — 1 tools)
*Requires Hazelcast or Infinispan*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_distributed_cache` | Distributed cache: members, statistics. | view=members: `get_distributed_cache_members`; view=stats: `get_distributed_cache_stats`. Works with Hazelcast and Infinispan embedded caches. Works with Hazelcast and Infinispan. |

### Spring State Machine (`StateMachineInspector` — 1 tools)
*Requires Spring State Machine*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_state_machine` | Spring State Machine: machines, current states, transitions. | view=machines: `get_state_machines`; view=current_states: `get_current_states`; view=transitions: `get_state_transitions`. Lightweight alternative to getStateMachines for runtime monitoring — returns machine ID, current state ID, and whether the machine is complete. |

### GraphQL (`GraphQLInspector` — 1 tools)
*Requires Spring for GraphQL*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_graphql` | GraphQL: schema, recent queries, errors. | view=schema: `get_graphql_schema`; view=queries: `get_graphql_queries`; view=errors: `get_graphql_errors`. Filters out error-free queries. |

### OpenAPI / Swagger (`OpenApiInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_openapi` | OpenAPI: the spec and the drift against the live endpoints. | view=spec: `get_openapi_spec`; view=changelog: `get_api_changelog`. Reports endpoints that exist in code but are not documented, and documented paths that don't have a matching endpoint. |
| `validate_openapi` | Validate the OpenAPI spec: check for missing responses, undocumented parameters, circular schema references, and deprecated operations. | Returns a list of warnings/issues. |

### TLS / mTLS (`TlsInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_tls` | TLS: certificates, SSL context, keystores, protocols and ciphers. | view=certificates: `check_certificate_expiry`; view=ssl_context: `get_ssl_context_info`; view=keystores: `get_tls_keystore_info`; view=protocols: `get_tls_protocols_and_ciphers`. Reports subject, issuer, expiry date, days remaining, and warns if any cert expires within 30 days. |
| `test_tls_handshake` | Test TLS handshake against a remote HTTPS endpoint. | Reports negotiated protocol, cipher suite, peer principal, certificate chain, and handshake duration. |

### LDAP (`LdapInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_ldap` | LDAP: context source, search config, connection pool and a directory search. | view=context_source: `get_ldap_context_source_info`; view=search_config: `get_ldap_search_config`; view=pool: `get_ldap_connection_pool_stats`; view=search: `search_ldap_directory`. search_base='ou=users,dc=example,dc=com', filter='(uid=john*)'. The source followed is the application's LdapTemplate's (else @Primary, else the first; `contextSourceBean` says which); a refused connection and a search base relative to the source's base are said in the answer. |
| `test_ldap_bind` | Result of an LDAP bind with the configured ContextSource: success or the error. | — |

### Kerberos / SPNEGO (`KerberosInspector` — 3 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `inspect_keytab` | Principals of a Kerberos keytab with their encryption types, and the file integrity check. | Also checks the JAAS config's keyTab option path. |
| `test_kerberos_login` | Result of a Kerberos login with the given principal and keytab: a TGT or the error. | — |
| `get_kerberos` | Kerberos: environment (krb5.conf, system properties), security config, JAAS. | view=environment: `get_kerberos_environment`; view=security_config: `get_kerberos_security_config`; view=jaas: `get_jaas_configuration` |

### MyBatis (`MyBatisInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_my_batis` | MyBatis: configuration, mappers, interceptors, cache, session factories. | view=configuration: `get_my_batis_configuration`; view=mappers: `get_my_batis_mappers`; view=interceptors: `get_my_batis_interceptors`; view=cache: `get_my_batis_cache_config`; view=sql_session: `get_my_batis_sql_session_info` |

### Apache Camel (`CamelInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_camel` | Camel: context, routes, route statistics, consumers, endpoints. | view=context: `get_camel_context_info`; view=routes: `get_camel_routes`; view=route_stats: `get_camel_route_stats`; view=consumers: `get_camel_consumers`; view=endpoints: `get_camel_endpoints` |

### RabbitMQ / AMQP (`AmqpInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_amqp` | RabbitMQ: connection, consumers, exchanges, queues, template. | view=connection: `get_amqp_connection_info`; view=consumers: `get_amqp_consumers`; view=exchanges: `get_amqp_exchanges`; view=queues: `get_amqp_queues`; view=template: `get_amqp_template_info` |

### Apache Dubbo (`DubboInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_dubbo` | Dubbo: application config, references, registry, services, thread pools. | view=application: `get_dubbo_application_config`; view=references: `get_dubbo_references`; view=registry: `get_dubbo_registry_status`; view=services: `get_dubbo_services`; view=thread_pools: `get_dubbo_thread_pool`. Provides overall Dubbo runtime configuration overview. |

### RocketMQ (`RocketMqInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_rocket_mq` | RocketMQ: consumers, producer, server, subscriptions, transactions. | view=consumers: `get_rocket_mq_consumers`; view=producer: `get_rocket_mq_producer_info`; view=server: `get_rocket_mq_server_info`; view=subscriptions: `get_rocket_mq_subscriptions`; view=transactions: `get_rocket_mq_transaction_info`. Reports whether the name server is reachable, and if brokers are discovered. |

### Alibaba Nacos (`NacosInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_nacos` | Nacos: config and its listeners, health, namespaces, services. | view=config: `get_nacos_config`; view=listeners: `get_nacos_config_listeners`; view=health: `get_nacos_health`; view=namespaces: `get_nacos_namespaces`; view=services: `get_nacos_services`. Returns the raw configuration content, type (yaml/properties/json), and last modified time. The default namespace has empty ID. |

### Alibaba Sentinel (`SentinelInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_sentinel` | Sentinel: datasources, flow rules, degrade rules, metrics. | view=datasources: `get_sentinel_datasources`; view=flow_rules: `get_sentinel_flow_rules`; view=degrade_rules: `get_sentinel_degrade_rules`; view=metrics: `get_sentinel_metrics` |

### Seata (`SeataInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_seata` | Seata: global, RM, TC and TM configuration and status. | view=global: `get_seata_global_config`; view=rm: `get_seata_rm_config`; view=tc: `get_seata_tc_status`; view=tm: `get_seata_tm_config` |

### Flowable BPM (`FlowableInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_flowable` | Flowable: process definitions, active instances, tasks, engine config. | view=process_definitions: `get_flowable_process_definitions`; view=active_instances: `get_flowable_active_instances`; view=tasks: `get_flowable_tasks`; view=engine: `get_flowable_engine_config` |

### Cassandra (`CassandraInspector` — 2 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_cassandra` | Cassandra: cluster, keyspaces, CQL session. | view=cluster: `get_cassandra_cluster_info`; view=keyspaces: `get_cassandra_keyspaces`; view=session: `get_cassandra_session_stats` |
| `test_cassandra_query` | Result of a CQL query against the live Cassandra cluster (SELECT, DESCRIBE or COUNT). | Supports SELECT, DESCRIBE, and COUNT queries. WARNING: executes against the live Cassandra cluster — use read-only queries only. |

### Zookeeper (`ZookeeperInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_zookeeper` | ZooKeeper: children, cluster status, a node, watchers. | view=children: `get_zk_children`; view=cluster: `get_zk_cluster_status`; view=node: `get_zk_node`; view=watchers: `get_zk_watchers`. Default path is '/' (root). |

### Classloading & System (`ClassloadingInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_classloading` | Class loading of the JVM; view selects the slice. | view=info: `get_classloading_info`; view=location: `find_class_location` |

### System Control (`SystemControlInspector` — 3 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `trigger_gc` | Trigger a garbage collection and show before/after memory comparison. | — |
| `dump_thread_stack` | Capture a full thread dump of all running threads with their stack traces. | Returns a compact summary (thread name, state, top stack frames) and detect deadlocks. |
| `dump_heap` | Trigger a heap dump (hprof format) to a temporary file. | Returns the file path. The dump can be analyzed with MAT, VisualVM, or jhat. Warning: may be large and cause a brief JVM pause. |

### Spring AOP (`AopInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_aop` | AOP aspects, advice and pointcuts; view selects the slice. | view=aspects: `get_aop_aspects`; view=advice: `get_aop_advice_info`; view=pointcuts: `get_pointcut_expressions` |

### Spring Cloud OpenFeign (`OpenFeignInspector` — 1 tools)

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_feign` | OpenFeign: clients, client config, interceptors, targets. | view=clients: `get_feign_clients`; view=config: `get_feign_client_config`; view=interceptors: `get_feign_interceptors`; view=targets: `get_feign_target_info` |

### Resource Limits (`ResourceLimitsInspector` — 2 tools)
*Always available — no classpath requirements. The first tools to check for latency in Kubernetes.*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_resource_limits` | Resource limits of this process: cgroup limits, TCP connection states. | view=limits: `get_resource_limits` (cgroup CPU, memory and pids limits, throttling, OOM kills, the open-files limit); view=tcp_states: `get_tcp_connection_states` (TCP sockets of the host by state and the busiest remote endpoints; CLOSE_WAIT growth signals a connection leak). The first thing to check for latency in Kubernetes. |

`get_resource_limits` reads `/proc/self/cgroup` and the cgroup files directly (no shell), so it works inside containers without `exec` access. Off Linux, or outside a cgroup, it reports `available: false` with a reason instead of guessing. `get_tcp_connection_states` reads `/proc/net/tcp{,6}` on Linux and runs a fixed `netstat -an -p tcp` (2 s timeout) on macOS/Windows; if netstat returns no sockets at all it reports `available: false` rather than "0 connections".

### Network Config (`NetworkConfigInspector` — 1 tools)
*Always available — no classpath requirements, no Spring context needed: registered in the embedded and the javaagent mode.*

| Tool | Description | Details |
|----------|-------------|-----------------|
| `get_network_config` | DNS, the JDK HTTP client and its pools; view selects the slice. | view=dns: `get_dns_info`; view=http_client: `get_http_client_config`; view=http_client_pools: `get_http_client_pool_stats`; view=http_connections: `get_http_connection_detail`. Warns about slow resolution and Kubernetes-style ndots/search-domain configurations. Warns when no timeout protects the caller from a hung downstream. RestTemplate/WebClient/RestClient pools are configured per bean and are not covered. |

Both answer the two network questions behind most "why is everything slow?" incidents. `get_http_client_config` reads the JDK system-property defaults (`sun.net.client.defaultConnectTimeout`/`defaultReadTimeout`, `http.keepAlive`, `http.maxConnections`, `http.proxyHost`/`https.proxyHost`/`http.nonProxyHosts`, `jdk.tls.client.protocols`/`https.protocols`) and performs no network I/O; `0`/unset timeouts are reported as `null` (infinite) and trigger the warnings. The per-bean pools of `RestTemplate`/`WebClient`/`RestClient` are not the default client and are not covered. `get_dns_info` (parameter `hostname`, default `localhost`) bounds the lookup to 5 s and reports a failure as `error`, never as a crash.

### Metric History — flight recorder (`MetricHistoryInspector` — 12 tools)
*Always available — no classpath requirements, no Spring context needed: registered in the embedded and the javaagent mode. Read-only.*

Every other inspector reports the present. The flight recorder samples a fixed set of process metrics every
`DEBUG_AGENT_METRICS_INTERVAL_SECONDS` (default 10 s) from the moment the agent is mounted — with the
application context in the embedded mode, at `-javaagent` premain in the javaagent mode — keeps the last
**720 samples** in a bounded ring buffer (2 h at the default cadence; `retention_minutes = interval × 720 / 60`)
and serves them through two tools, so the model can answer "is it growing", "when did it start" and "is it
getting worse" instead of only "how is it right now". It only observes: one daemon thread, a fixed-size
buffer, no process spawn, a collector that throws has its sample dropped, and it stops when the context closes.

| Tool | Description | Details |
|----------|-------------|-----------------|

| Metric | Kind | Unit | Source on the JVM |
|---|---|---|---|
| `rss_bytes` | gauge | bytes | `/proc/self/statm` on Linux; **null on macOS/Windows** (no cheap source without spawning `ps`) |
| `heap_used_bytes` | gauge | bytes | `Runtime.totalMemory() - Runtime.freeMemory()` |
| `cpu_percent` | per_interval | percent_of_one_core | `com.sun.management.OperatingSystemMXBean.getProcessCpuTime()` deltas (user+system); 100 = one full core; null on JVMs without that bean |
| `thread_count` | gauge | count | OS threads (`/proc/self/task`) on Linux, otherwise `ThreadMXBean.getThreadCount()` (JVM threads incl. daemons) |
| `open_fds` | gauge | count | `/proc/self/fd` on Linux, `/dev/fd` on macOS (the calling process's descriptors, listing's own included); **null on Windows** |
| `active_requests` | gauge | count | in-flight table of `RequestCaptureFilter` (embedded mode with the filter registered); **null in javaagent mode** and without the servlet API |
| `request_rate` | per_interval | per_second | cumulative request counter of `RequestCaptureFilter`; **null in javaagent mode** |
| `request_latency_ms` | per_interval | ms | average duration of the requests completed in the interval; `null` when none completed; **null in javaagent mode** |
| `response_5xx_rate`, `response_4xx_rate` | per_interval | per_second | cumulative 5xx / 4xx counters of `RequestCaptureFilter`; **null in javaagent mode** |
| `error_rate` | per_interval | per_second | ERROR log events captured by `LogInspector`'s Logback appender (not 5xx responses); **null without Logback** |
| `gc_pause_ms` | per_interval | ms | `GarbageCollectorMXBean.getCollectionTime()` summed over all collectors |
| `gc_count` | gauge | count | GC cycles since the agent was mounted (`GarbageCollectorMXBean.getCollectionCount()`, all collectors) |
| `loaded_classes` | gauge | count | `ClassLoadingMXBean.getLoadedClassCount()` (JVM-specific extra) |

The first thirteen names, kinds, units and meanings are the cross-port contract shared with every
debug-agent port. `per_interval` values describe the interval that ended at the sample
(`(counter - previous) / seconds`); the first sample has none. The javaagent cannot insert
`RequestCaptureFilter` into the host's filter chain, so its request metrics are reported as unavailable
(`unavailable_metrics`) instead of reading as "no traffic".

**Trend rule** (identical in both tools): take the non-null values of the window in order, `k = n / 3`, and
compare the mean of the first `k` values with the mean of the last `k` (with `k == 0` the first and the last
value). Both zero → `flat`, change 0. First mean zero → `rising` with `change_percent: null` and the row note
"was zero at the start of the window". Otherwise `change_percent = (lastMean - firstMean) / |firstMean| × 100`:
`>= 10` → `rising`, `<= -10` → `falling`, else `flat`; no value → `unknown`.

The `note` field joins these with `"; "` when several apply:

- fewer than three samples in the window: `only N sample(s) in the window: trends become meaningful after a few minutes`
- the oldest retained sample is younger than 120 s: `history covers only N s since the agent was mounted: start-up effects can dominate trends`
- `get_metric_history` only, no value in the window: `no value in the window: <description>`

`DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0` disables sampling; both tools then answer with
`error: "metric history is disabled: DEBUG_AGENT_METRICS_INTERVAL_SECONDS=0"`.

---

## Architecture

```
┌──────────────────────────────────────────────────────────────┐
│                     Your Spring Boot App                      │
│                                                               │
│  ┌─────────────────────────────────────────────────────────┐ │
│  │                  spring-debug-agent                      │ │
│  │                                                          │ │
│  │  ┌──────────┐     ┌──────────┐     ┌─────────────┐     │ │
│  │  │  Web UI  │────▶│  Engine  │────▶│     LLM     │     │ │
│  │  │  /agent  │     │ (reason) │     │   Client    │     │ │
│  │  └──────────┘     └────┬─────┘     └─────────────┘     │ │
│  │                         │                                │ │
│  │    ┌────────────────────┼────────────────────────┐      │ │
│  │    │        78 Inspectors (131 tools)            │      │ │
│  │    │                    │                        │      │ │
│  │  ┌─▼──┐ ┌────┐ ┌──────┐ ┌─────┐ ┌─────┐ ┌─────┐ │      │ │
│  │  │JVM │ │Spng│ │Watch │ │ JMX │ │Reqs │ │Metrc│ │      │ │
│  │  │ 14 │ │ 10 │ │  7   │ │  4  │ │  6  │ │  3  │ │      │ │
│  │  └────┘ └────┘ └──────┘ └─────┘ └─────┘ └─────┘ │      │ │
│  │  ┌────┐ ┌────┐ ┌──────┐ ┌─────┐ ┌─────┐ ┌─────┐ │      │ │
│  │  │Evt │ │Bean│ │Cache │ │ JPA │ │Tasks│ │Logs │ │      │ │
│  │  │ 2  │ │ 3  │ │  3   │ │  3  │ │  2  │ │  3  │ │      │ │
│  │  └────┘ └────┘ └──────┘ └─────┘ └─────┘ └─────┘ │      │ │
│  │  ┌──────┐ ┌────────┐ ┌──────────┐ ┌──────────┐  │      │ │
│  │  │ Txn  │ │RestCli │ │EndpointT │ │   Web    │  │      │ │
│  │  │  5   │ │   4    │ │    5     │ │    3     │  │      │ │
│  │  └──────┘ └────────┘ └──────────┘ └──────────┘  │      │ │
│  └──────────────────────────────────────────────────────────┘ │
└──────────────────────────────────────────────────────────────┘
```

### How it works

1. **User** types a question in the chat UI (`/agent`)
2. **Engine** sends the conversation + tool schemas to the LLM
3. **LLM** decides which tools to call (function calling)
4. **ToolExecutor** invokes the tool against the live JVM/Spring context
5. Results are fed back to the LLM for analysis
6. LLM responds with findings — repeat until the question is answered
7. Response streams to the UI via SSE (with 15-second heartbeats, Stop / Esc cancellation, markdown with built-in syntax highlighting, collapsible tool badges, and mobile layout)

### Key Design Decisions

| Decision | Rationale |
|----------|-----------|
| **Embedded** (not external attach) | Zero friction — works in any IDE, no JVM attach permissions |
| **131 tools, zero hard dependencies** | All optional inspectors use `@ConditionalOnClass` — agent JAR never forces a dependency |
| **Custom HTTP client** (not Spring AI) | Minimal dependencies, works with any OpenAI-compatible endpoint |
| **ByteBuddy** (not JDI) | Runtime bytecode enhancement, no separate agent process |
| **Self-contained UI** (no CDN) | Works in enterprise environments with no internet access |
| **Spring Boot Starter** | Auto-configures everything — just add the dependency |

---

## Project Structure

```
spring-debug-agent/
├── pom.xml                          # Parent POM (multi-module)
├── agent/                           # Core library (the dependency users add)
│   ├── pom.xml                      # Standalone POM (no parent)
│   └── src/main/java/com/debugagent/
│       ├── autoconfigure/           # Spring Boot auto-configuration
│       │   ├── DebugAgentAutoConfiguration.java
│       │   ├── DebugAgentProperties.java
│       │   └── MetricSamplerLifecycle.java # Starts the flight recorder with the context, stops it on close
│       ├── llm/                     # LLM client layer
│       │   ├── OpenAiClient.java    # HTTP client with retry + streaming
│       │   └── model/               # ChatMessage, ToolCall, ChatRequest...
│       ├── tool/                    # Tool framework
│       │   ├── annotation/          # @DebugTool, @ToolParam
│       │   ├── ToolRegistry.java    # Discovers and registers tools
│       │   └── ToolExecutor.java    # Invokes tools, marshals args
│       ├── inspector/               # 78 diagnostic inspectors (131 tools)
│       │   ├── JvmInspector.java        # Threads, memory, GC, heap, process info
│       │   ├── ResourceLimitsInspector.java # cgroup CPU/memory/pids limits + TCP socket states
│       │   ├── NetworkConfigInspector.java # Default HTTP client timeouts/pool/proxy/TLS + DNS resolver info
│       │   ├── MetricHistoryInspector.java # Flight recorder: get_metric_trends / get_metric_history
│       ├── metrics/                  # Flight recorder core (MetricRecorder ring buffer, MetricSample, MetricDef)
│       │   ├── SpringInspector.java      # Beans, config, annotations, methods
│       │   ├── MBeanInspector.java       # JMX MBean browsing
│       │   ├── RequestInspector.java     # HTTP request tracing + error search
│       │   ├── MetricsInspector.java     # Micrometer metrics
│       │   ├── TransactionInspector.java # Spring transaction monitoring
│       │   ├── RestClientInspector.java  # Outbound HTTP call tracking
│       │   ├── EndpointTestInspector.java # Active API probing + batch testing
│       │   ├── WatchPoint*.java          # ByteBuddy runtime instrumentation
│       │   └── ...                       # DataSource, Cache, JPA, Tasks, Logs, etc.
│       ├── engine/                  # Reasoning loop
│       │   └── DebugAgentEngine.java
│       └── web/                     # Embedded UI + REST
│           ├── AgentController.java # SSE streaming endpoints
│           └── ChatPageHtml.java    # Single-file chat UI
│
├── demo/                            # Demo app (Order Management System)
│   └── ...
│
├── javaagent/                       # Javaagent module (zero-code-attach mode)
│   ├── pom.xml                      # Shade plugin: fat JAR + package relocation
│   └── src/main/java/com/debugagent/javaagent/
│       ├── JavaAgentBootstrap.java  # premain() entry + ByteBuddy instrumentation
│       ├── AgentClassLoader.java    # Child-first ClassLoader for isolation
│       ├── AgentLauncher.java       # Init entry loaded by child CL
│       ├── AgentHttpServer.java     # JDK HttpServer (port 9900) + SSE + Chat UI
│       ├── StandaloneInspectorFactory.java  # Creates all inspectors without Spring DI
│       ├── SpringRunAdvice.java     # ByteBuddy advice: captures SpringApplication.run() return
│       └── AgentConfig.java         # Multi-source config (args → sysprops → env)
│
├── docker/                           # Docker infrastructure for demo
│   └── kdc/                          # MIT Kerberos KDC (Dockerfile, init script, keytab output)
│       ├── Dockerfile                # Ubuntu 22.04 + krb5-kdc
│       ├── init-kdc.sh               # Auto-creates realm, principals, exports keytab
│       └── keytabs/                  # Generated keytab (demo.keytab) and krb5.conf
│
├── docker-compose.yml                # All 13 external dependencies (single file)
├── e2e-tests/                       # End-to-end test suite (80 tools)
│   ├── fast-e2e-test.js             # Fast batch test runner (original 55 tools)
│   ├── new-tools-test.js            # v0.4.0 new tools test (25 tools)
│   ├── v05-new-tools-test.js        # v0.5.0 new tools test (32 tools)
│   ├── v06-new-tools-test.js        # v0.6.0 new tools test (29 active tools)
│   ├── jvm-spring-tests.js          # JVM/Spring tool tests
│   ├── infra-web-tests.js           # Infrastructure/Web tool tests
│   ├── watchpoint-tests.js          # WatchPoint lifecycle tests
│   └── test-runner.js               # Orchestrates all test files
├── e2e-data-setup.sh                # Generates test data before E2E run
└── demo-record.js                   # Playwright automated demo recorder
```

---

## Demo Application

The `demo` module is an **Order Management System** with realistic complexity:

- **3 JPA entities** (Customer, Order, OrderItem) with relationships
- **Multi-step transactional service** (`OrderService.createOrder`) with pricing, credit check, async deduction
- **H2 in-memory database** with auto-initialized test data
- **HikariCP connection pool** with full statistics
- **Spring Cache** (`@Cacheable` on PricingService)
- **Scheduled tasks** (`@Scheduled` revenue reports + stock checking)
- **Async thread pool** (`@Async` for credit deduction)
- **Apache HttpClient5** connection pool for outbound calls
- **Hibernate statistics** enabled for query analysis
- **Actuator endpoints** for health checks
- **REST API** for order CRUD operations

#### External Infrastructure (Docker)

The demo integrates with **13 Docker services** covering all inspectors. All services are defined in a single `docker-compose.yml`:

| Service | Port(s) | Inspector Coverage |
|---------|---------|-------------------|
| Redis | 6379 | `RedisInspector` |
| MongoDB | 27017 | `MongoDbInspector` |
| Elasticsearch | 9200 | `ElasticsearchInspector` |
| Redpanda (Kafka) | 9092 | `MessagingInspector` |
| Vault | 8200 | `VaultInspector` |
| MinIO | 9000, 9001 | `ObjectStorageInspector` |
| RocketMQ NameServer + Broker | 9876, 10911 | `RocketMqInspector` |
| Nacos | 8848, 9848 | `NacosInspector`, `CloudInspector` |
| RabbitMQ | 5672, 15672 | `AmqpInspector` |
| Cassandra | 9042 | `CassandraInspector` |
| Seata TC Server | 8091, 7091 | `SeataInspector` |
| MIT Kerberos KDC | 88, 749 | `KerberosInspector` |
| Zookeeper | 2181 | `ZookeeperInspector` |

```bash
# Start all external dependencies
docker compose up -d

# Verify all services are running
docker compose ps
```

> All services are **fail-safe** — the demo starts successfully even if some containers are down. Inspectors simply report `not_configured` or `unavailable` for missing services.

#### Kerberos KDC Setup

The Kerberos inspector requires a running KDC and keytab file. The Docker KDC container (`demo-kdc`) auto-provisions everything:

- **Realm**: `DEMO.LOCAL`
- **Principals**: `HTTP/localhost@DEMO.LOCAL`, `demo-user@DEMO.LOCAL`, `demo-admin@DEMO.LOCAL`
- **Keytab output**: `docker/kdc/keytabs/demo.keytab`

```bash
# Start the KDC (also started by `docker compose up -d`)
docker compose up -d kdc

# Verify the keytab was generated
klist -kt docker/kdc/keytabs/demo.keytab
```

When starting the demo with Kerberos enabled, you must pass JVM flags to open the `java.security.jgss` module for keytab inspection:

```bash
java \
  --add-opens java.security.jgss/sun.security.krb5.internal.ktab=ALL-UNNAMED \
  --add-opens java.security.jgss/sun.security.krb5=ALL-UNNAMED \
  -Djava.security.krb5.conf=demo/src/main/resources/krb5.conf \
  -jar demo/target/spring-debug-agent-demo-0.1.0-SNAPSHOT.jar
```

Without these flags, `inspect_keytab` will fail with `IllegalAccessException` (module access restriction in Java 17+). All other Kerberos tools work without the flags.

### Run the demo

```bash
cd spring-debug-agent

# 1. Start external dependencies (Redis, MongoDB, Kafka, Vault, MinIO, etc.)
docker compose up -d

# 2. Build
mvn clean install -pl agent -DskipTests
mvn package -pl demo -DskipTests

# 3. Run with an LLM provider (example: ZhipuAI GLM-4.6)
#    Include Kerberos JVM flags for full inspector coverage
java \
  -Ddebug-agent.llm.base-url=https://open.bigmodel.cn/api/paas/v4 \
  -Ddebug-agent.llm.api-key=YOUR_API_KEY \
  -Ddebug-agent.llm.model=glm-4.6 \
  --add-opens java.security.jgss/sun.security.krb5.internal.ktab=ALL-UNNAMED \
  --add-opens java.security.jgss/sun.security.krb5=ALL-UNNAMED \
  -Djava.security.krb5.conf=demo/src/main/resources/krb5.conf \
  -jar demo/target/spring-debug-agent-demo-0.1.0-SNAPSHOT.jar
```

Then open `http://localhost:8080/agent` and try asking:

- "Check the JVM memory, GC stats, and process info"
- "List all JMX MBean domains and show HikariCP pool attributes"
- "Show me recent HTTP requests with their status codes and latency"
- "Show me all error requests (4xx and 5xx)"
- "Inspect the OrderService bean — what are its dependencies and annotations?"
- "Set a watch point on OrderService.getAllOrders"
- "Show the P95 latency for HTTP requests"
- "List all Micrometer metrics with 'jvm' prefix"
- "Check for circular bean dependencies"
- "Trigger GC and show before/after memory comparison"
- "What's the current transaction status? Show transaction stats"
- "Search logs for 'order' and show log statistics"
- "Test the /api/orders endpoint and batch-test all GET endpoints"
- "Show me the servlet filter chains and endpoint coverage"
- "Show me the Spring Security configuration and authentication details"
- "Are there any slow SQL queries? Check for connection leaks"
- "What's the Redis server info? Show me the slowlog"
- "Check all circuit breakers and retry stats"
- "Profile CPU hotspots for 3 seconds"
- "Show me the database migration history and pending migrations"
- "Show me the Kerberos security config — ticket validator, SPNEGO filter, authentication provider"
- "Inspect the keytab file and list all principals and encryption types"
- "Check the RabbitMQ queues, consumers, and exchange topology"
- "Show me the RocketMQ producer and consumer info"
- "List all Nacos registered services and configuration"
- "Check the Cassandra cluster topology and keyspaces"
- "Show me the Seata global transaction config and TC server status"
- "Check the Zookeeper cluster status and registered watchers"
- "Show me the Camel routes and their performance stats"

### E2E Test Suite

The diagnostic tools are exercised by automated E2E tests:

```bash
# 1. Generate test data (orders, HTTP traffic, logs, cache)
bash e2e-data-setup.sh

# 2. Run the fast E2E test (original 55 tools, 6 groups, ~5 min)
node e2e-tests/fast-e2e-test.js

# 4. Run the v0.6.0 new tools test (29 active tools, 9 batches)
node e2e-tests/v06-new-tools-test.js

# Or run individual test suites:
node e2e-tests/jvm-spring-tests.js      # 23 JVM/Spring tools
node e2e-tests/infra-web-tests.js        # 25 infrastructure/Web tools
node e2e-tests/watchpoint-tests.js       # 7 WatchPoint/classloading tools
```

---

## Requirements

- **Java 17+**
- **Spring Boot 3.x**
- An OpenAI-compatible LLM API key

## Build

```bash
mvn clean package -DskipTests
# agent/target/spring-debug-agent-*.jar   (core library)
# demo/target/spring-debug-agent-demo-*.jar (executable fat JAR)
```

## Publishing

Releases are fully automated via GitHub Actions:

```bash
git tag v0.6.0
git push origin v0.6.0
```

The CI pipeline will:
1. Build and GPG-sign the artifact
2. Deploy to Maven Central
3. Create a GitHub Release with auto-generated notes
4. Bump the version to the next SNAPSHOT

## Built With

[![ggcode](https://img.shields.io/badge/built%20with-ggcode-blue)](https://github.com/topcheer/ggcode)

This project was built using [ggcode](https://github.com/topcheer/ggcode) — an AI coding assistant for terminal-based development.

## Integration Modes Comparison

| Feature | Embedded (Maven dependency) | Javaagent (-javaagent flag) |
|---------|---------------------------|---------------------------|
| Setup | Add dependency + config | Add JVM flag |
| Code changes | Add `debug-agent` dep to pom.xml | None |
| Port | App's port (e.g., :8080/agent) | Separate port (:9900) |
| UI path | `/agent` | `/` |
| Spring context | Full DI (beans, auto-config) | Captured at runtime |
| Tools | All inspectors via auto-config | Same inspectors, manual init |
| ClassLoader | App CL (shared) | Isolated child CL |
| Use case | Dev/debug (intentional) | Prod debug (zero-code) |

---

## Changelog

### v0.19.0 (2026-12-16)

**Breaking for callers of the old tool names: 63 merged tools replace 215 slice tools (a `view` selects the slice; an old name answers with the new name and view until 0.20.0), 22 new tools, and the definitions sent to the model per turn go from 251 tools / 84,912 bytes to 120 tools / 43,113 bytes.** New setting `debug-agent.llm.max-tools-per-request` (alphabetical prefix of the tool names; the rest stay registered and answer with a note). ByteBuddy 1.18.17: `-javaagent` captures the Spring context on JDK 27 without the experimental flag. The release workflow runs continuous integration after the version-bump commit and stops before deploying when it is red.

Full notes: https://github.com/topcheer/spring-debug-agent/releases/tag/v0.19.0

### v0.18.1 (2026-12-15)

**Release workflow and tests only: no change to the agent's behaviour.** After a release, the workflow now points `javaagent` and `demo` at the agent's next SNAPSHOT itself and fails if the three POMs disagree (before, only the agent was bumped and the other two needed a manual commit). The cancel-during-tool-batch test waits for the batch to be running before disconnecting and the heartbeat test starts its clock at the response; the smoke test's minimum tool count is 261 registered / 251 offered. Engine, tools, parameters and keys are those of 0.18.0; known limitations unchanged.

Full notes: https://github.com/topcheer/spring-debug-agent/releases/tag/v0.18.1

### v0.18.0 (2026-12-15)

**M8: contract keys on the JVM tools, four new tools, and watch points that finally record.** `get_gc_stats` and `get_recent_logs` now answer with an object instead of an array, and `get_recent_logs` returns 20 entries by default; `get_health_component_detail` requires `component_name`. New: `get_cors_config`, `get_alloc_profile` (JFR allocation sampling over a window the tool records itself), `diff_threads`, `get_pinned_threads` - 261 tools, 251 offered by default.

- **Watch points record now**: `add_watch_point` never recorded since it was introduced (the advice was rejected, and already-loaded classes could not be retransformed); it works in embedded and javaagent mode.
- **The javaagent keeps its own ByteBuddy and Jackson** (relocated to `com.debugagent.internal.*`): a host keeps the Jackson version it ships.
- **Contract keys** on `detect_deadlocks`, `get_thread_summary`, `get_process_info` (`hostname`), `get_health_component_detail`; **`search_loaded_classes`** is 8x faster on a heavy class path and says what it scanned; long inputs are redacted in linear time and JWTs as whole tokens.
- **Tests of the javaagent module run with `mvn verify`** (after the shaded JAR exists) and fail instead of skipping when the product is missing.
- Known limitations: with `-javaagent` on Java 25+ the Spring context is not captured (JVM-only mode after 120 s); `get_alloc_profile` needs Java 14+, `get_pinned_threads` Java 21+.

Full notes: https://github.com/topcheer/spring-debug-agent/releases/tag/v0.18.0

### v0.17.0 (2026-12-14)

**Chat page upgrade: stop generating, built-in syntax highlighting, and mobile layout (M7).** No breaking changes; the three-argument `chat` signature is unchanged.

- **Stop generating**: Stop button and `Esc` key abort an in-flight reply, keeping the partial answer and appending a `Stopped` notice instead of a connection error.
- **Server disconnect handling & 15-second SSE heartbeat**: both Spring MVC (`AgentController`) and the standalone javaagent server (`AgentHttpServer`) emit `: ping` comments every 15 seconds while generating and detect disconnects on callbacks or failed writes. At the next engine checkpoint, unexecuted tool calls are recorded as `{"error": "cancelled by user"}` so conversation history stays paired and no follow-up or summary model call is made.
- **Built-in syntax highlighting**: zero-dependency highlighter for JSON, SQL, shell (`bash`/`sh`), and logs (timestamps, `ERROR`/`WARN`, stack frames); text is HTML-escaped before any tag is added, blocks over 20000 characters stay plain, and `Copy` still copies raw code.
- **Mobile layout & collapsible tool badges**: `100dvh`, safe-area insets, 16px input font, 44x44 touch target, `visualViewport` scroll following the on-screen keyboard, horizontal momentum scrolling on code blocks, single-line tool name ellipsis, and `+N` collapse beyond two rows.
- **Client-side base path**: the chat page now computes its base path from `window.location.pathname` in the browser.

### v0.16.0 (2026-12-14)

**Tool results are now trimmed by budget and shape instead of being cut at 8000 characters.** No new tools; the tool list is unchanged.

- **Old behaviour**: a serialized tool result longer than 8000 characters was cut at exactly 8000 characters with a note appended, so the model could receive half a JSON document.
- **New behaviour**: a result is measured after secret redaction, in characters. Within the budget it is returned untouched. Over the budget it is trimmed by shape in rounds that each start from the original result: arrays with more than 50 items keep the first 20 items (then 10, 5, 2 until the result fits) and the object holding the array gets a `<field>_truncated` count; string values longer than 2000 characters keep their first 2000 characters followed by `… [truncated, total N chars]`; objects and arrays nested seven levels deep or deeper become `[object, depth limit]`. A trimmed result carries `"truncated": true` (a top-level array becomes `{"items": [...], "items_truncated": N, "truncated": true}`, a top-level string becomes `{"result": "...", "truncated": true}`).
- **Fallback**: a result that still does not fit becomes `{"error": "result too large", "chars": N, "preview": "..."}` with the first 2000 characters (or `budget - 400` below a 2400 budget) as the preview; the preview is shortened until that object itself fits. Output is always valid JSON and never splits a character.
- **Budget setting** (embedded starter): `debug-agent.tool-result-max-chars` property or `DEBUG_AGENT_TOOL_RESULT_MAX_CHARS` environment variable. (javaagent): agent arg `tool-result-max-chars`, `-Ddebug-agent.tool-result-max-chars` or `DEBUG_AGENT_TOOL_RESULT_MAX_CHARS`. Default `12000` characters. An integer (optional sign, ASCII digits, not trimmed) is clamped to `1000`..`100000`; any other text (unset, empty, `1.0`, `1_000`, ` 500 `) gives the default.

### v0.15.1 (2026-12-13)

**Fix release: accepted tool calls now always start running immediately instead of queueing behind stuck tools.** No new tools.

- **Zero-queue bounded worker pools**: both `ToolExecutor` and `ToolTimeouts` now use `SynchronousQueue` pools with `core = max = 16` (`allowCoreThreadTimeOut(true)`, `AbortPolicy`), so every accepted call starts immediately on a worker slot and a burst of stuck tools drains in one stuck duration rather than a few core threads draining a queue.
- **Immediate overflow rejection**: calls above the 16-slot bound are rejected immediately with `tool '<name>' rejected: tool executor is busy` instead of queueing behind stuck tools and reporting a timeout without ever having run.
- **Full nested I/O concurrency**: the I/O timeout pool allows all 16 concurrent tool workers to run a nested I/O or host-callback operation simultaneously without queueing, rejecting a 17th concurrent I/O call immediately with `I/O timeout executor is busy`.
- **Timeout behaviour unchanged**: 30 s default (`debug-agent.tool-timeout-seconds` / `DEBUG_AGENT_TOOL_TIMEOUT_SECONDS`), per-tool overrides (`dump_heap` 120 s, profiling 45 s), and the unified `tool '<name>' timed out after <N> seconds` error once the deadline fires.

### v0.15.0 (2026-12-13)

**Every tool call is now bounded by a timeout backstop and bounded worker pools, and read-only calls run concurrently.** No new tools.

- **Per-tool timeout backstop**: every tool call defaults to a 30-second limit (`debug-agent.tool-timeout-seconds` / `DEBUG_AGENT_TOOL_TIMEOUT_SECONDS`). Exceeding the limit interrupts execution and returns `{"error": "tool '<name>' timed out after <N> seconds"}` without holding up the turn.
- **Per-tool limits**: heavy tools declare their own upper bound via `@DebugTool(timeoutSeconds = ...)`, including `dump_heap` at 120 seconds and `get_cpu_hotspots` / `get_allocation_hotspots` at 45 seconds.
- **Bounded worker pools**: tool execution (`ToolExecutor`, max 16 daemon threads) and in-tool I/O waits (`ToolTimeouts`, separate pool, max 16 daemon threads) are strictly bounded so stuck tools cannot leak threads, returning a clear rejection error when saturated.
- **In-tool I/O timeouts**: connect (3-5 s), read (10 s) and total budgets added across database (`DataSourceInspector`), Redis, LDAP, Kerberos, TLS handshake, Nacos, ZooKeeper, object storage (S3/MinIO), MongoDB, Vault, Cassandra, AMQP, endpoint probing, and existing subprocess checks.
- **Capped batch and duration parameters**: `test_endpoint_batch` caps at 20 endpoints and a 20 s total budget; `trigger_gc` clamps `wait_ms` to `0..10000` (5 s cooldown); `dump_heap` adds a 30 s cooldown; `get_heap_histogram` clamps `limit` to `1..200` (5 s cooldown cache); `dump_thread_stack`, `search_ldap_directory`, `get_redis_slowlog` and profiling durations are clamped; Nacos, MongoDB and S3 listing tools cap N+1 expansion within a 10 s budget.
- **Health checks and host callbacks**: Actuator `get_health_status` and `get_health_component_detail` run with a 10-second timeout.
- **Concurrent read-only calls**: contiguous read-only tool calls in a single turn run concurrently (max 4) with results emitted in call order, while mutating calls stay strictly serial — in both the embedded starter and the javaagent.
- **Javaagent argument**: new `tool-timeout-seconds` agent arg (alongside `-Ddebug-agent.tool-timeout-seconds` and `DEBUG_AGENT_TOOL_TIMEOUT_SECONDS`).

### v0.14.0 (2026-12-13)

**Rate limiting can no longer be bypassed with a forged `X-Forwarded-For`.** No new tools.

- Before, the agent trusted the first entry of `X-Forwarded-For` unconditionally. A client that is not
behind a reverse proxy could send a different value on every request and get a fresh quota each time.
- The forwarding header is now only honoured when the request comes directly from a trusted proxy.
Trusted by default: loopback and private-network addresses. Additional proxies go into the new setting
`debug-agent.trusted-proxies` / `DEBUG_AGENT_TRUSTED_PROXIES` (comma-separated addresses or CIDR ranges).
- With a trusted proxy, the client address is found by walking `X-Forwarded-For` from the right, skipping
trusted proxies; entries the client added on the left have no effect. Other forwarding headers
(`X-Real-IP`, `CF-Connecting-IP`) are ignored. IPv6 forms with brackets, a port or a zone id are handled.
- One resolver (`AgentRequestGuard`) is used for every purpose, in both the embedded starter and the
javaagent: chat rate limiting and the client address recorded by the request capture filter.
- Secret redaction is the identity for JSON that holds no secret: key order and number text are preserved
(covered by a test).

**If you run behind a reverse proxy, add its address or range to `DEBUG_AGENT_TRUSTED_PROXIES`.** Without
it, every request is counted against the proxy's address and all clients share one quota.

### v0.13.0 (2026-12-13)

**Secrets never leave the process in plain text, and nothing can switch that off.** No new tools.

- **One redaction step at the engine exit**: every tool result (nested objects, arrays, JSON embedded in
strings) and every tool error message is redacted before it is added to the conversation - at the executor
and again in the engine. Previously masking depended on each inspector remembering to do it.
- **One mask format**: `[REDACTED]` everywhere; `***` and the other partial masks are gone, and the mask
does not reveal the original length.
- **Key rules**: password, secret, token, api key, connection string, credential, authorization, cookie,
session id, jwt, bearer, dsn and the like. Metadata keys such as `password_policy`, `token_count` and
`has_secret` stay readable.
- **Value patterns, whatever the key name**: JWTs, PEM private keys, `sk-` / `ghp_` / `AKIA`-style tokens,
`user:password@` in URLs, `Password=` / `AccountKey=` in connection strings, sensitive query-string
parameters, `Bearer` / `Basic` credentials and the `Authorization`, `Cookie`, `Set-Cookie`, `X-API-Key`
headers.
- **Source hardening**: bean fields, system properties, configuration text (YAML, properties, JSON), Nacos
config, ZooKeeper node content, LDAP and Kerberos settings, Redis commands, MBean attribute values, HTTP
session attributes, WebSocket frames and SQL statements are redacted where they are produced.
- **Session IDs**: the session tools return a hash prefix instead of the raw session ID.

**Breaking**

- Masked values now read `[REDACTED]`.
- `get_http_sessions` no longer accepts `includeDetails`; the model cannot ask for unmasked detail.
- Session tools no longer return raw session IDs.
- A tool field named `connection_string` is masked as a whole.

### v0.12.3 (2026-12-13)

**Lower cost per request, stable prompt prefix.** No new tools; output keys and tool behavior are
unchanged.

- **Tool order**: tool definitions are sent sorted by name. The registry is backed by a
`ConcurrentHashMap`, so the order was unspecified and the prefix could change from request to request,
which defeated provider-side prompt caching.
- **System prompt**: it no longer repeats every tool's name and description - the tools array already
carries them. It now holds one sentence and the sorted list of diagnostic categories: 1.1 KB instead of
16.6 KB.
- **Caching**: tool definitions and the system prompt are computed once and reused while the registry is
unchanged; registering a tool or flipping the mutating-tools switch invalidates them. The engine no
longer refetches them on every tool round.
- `EndpointTestInspectorHttpClientReuseTest` binds an exclusively probed free port (it could collide on
dual-stack hosts).

Measured per request: 71.0 KB of prefix (tools plus system prompt) down to 55.6 KB, byte-identical
across consecutive requests (covered by tests).

### v0.12.2 (2026-12-12)

**Security and correctness fixes.** No new tools; output keys are unchanged.

- **LLM timeout**: `debug-agent.llm.timeout-seconds` (and `LLM_TIMEOUT_SECONDS`) is honored. The client
accepted the value but sent every request with a hardcoded 120 s timeout. The connect timeout is capped
at 30 s, and the retry settings from the configuration now reach the client.
- **Secret masking**: `get_configuration_properties_report`, `get_bean_details` and `get_property` mask
sensitive fields through one shared helper before anything reaches the model. `@ConfigurationProperties`
and bean fields such as `apiKey` or `password` used to be returned in plaintext.
- Redis tools (`get_redis_info`, `get_redis_slowlog`, `get_redis_key_info`) close their connections.
- javaagent HTTP server: SSE event data is split per line, so a payload containing newlines no longer
breaks the stream framing.
- `dump_heap` writes only under the temp directory (after normalization and symlink resolution).
- The endpoint test inspector reuses its `HttpClient` instances instead of creating one per request.

### v0.12.1 (2026-12-10)

**Runtime switch** (embedded and javaagent modes): opt in with `debug-agent.runtime-toggle=true`
(`DEBUG_AGENT_RUNTIME_TOGGLE`; javaagent agent arg `runtime-toggle=true`) to switch a running agent on
and off - from the application with `com.debugagent.RuntimeSwitch.setEnabled(boolean)` / `isEnabled()`
(also registered as a bean), or through a switch file (`debug-agent.enabled-file` /
`DEBUG_AGENT_ENABLED_FILE`, polled once a second). While switched off every agent endpoint answers 404
before CORS and auth (embedded: the host application's own 404; javaagent: the agent's HTTP server) and
the flight recorder pauses; sessions and history are kept. `debug-agent.enabled=false` stays a hard-off.
No new tools.

### v0.12.0 (2026-12-08)

**New tools** (read-only, embedded and javaagent modes): `get_metric_trends` and `get_metric_history`, the
flight recorder over process metrics (heap, CPU, threads, GC, request and error rates, loaded classes)
sampled every `DEBUG_AGENT_METRICS_INTERVAL_SECONDS` with the last 720 samples kept (2 h at the default),
trend detection and downsampling. Embedded mode starts it with the application context (`SmartLifecycle`),
the javaagent at premain; `RequestCaptureFilter` and `LogInspector` now keep cumulative request and
ERROR counters next to their ring buffers. README tool tables were reconciled with the registry (255 -> 257 tools). The flight recorder's ERROR
counter counts each event once even when several `LogInspector` instances live in one JVM.

### v0.11.2 (2026-12-07)

**Fixes, found by following the Quick Start with the published package:**

- Tool results are sent to the LLM with the OpenAI field names: `ChatMessage` serialised
  `toolCalls` / `toolCallId` instead of `tool_calls` / `tool_call_id`, so OpenAI-compatible
  providers did not recognise the tool round-trip (embedded and javaagent modes).
- Embedded mode reads the documented `LLM_BASE_URL` / `LLM_MODEL` environment variables
  (property -> `LLM_*` -> default). An unexpanded `${LLM_API_KEY}` placeholder counts as
  unset instead of being sent as the key.
- The chat UI is served as `text/html` whatever the `Accept` header says, and answers on
  `/agent` and `/agent/`.
- Identifiers such as `get_build_info` are no longer rendered as emphasis in the chat UI.
- javaagent: optional `debug-agent.host` (agent arg `host=`, env `DEBUG_AGENT_HOST`) binds
  the agent's HTTP server to loopback; the default (all interfaces) is unchanged.
- README Quick Start: `export LLM_API_KEY`, other providers, the released JAR download and
  the bind behaviour; javaagent README: download step and the host option.

### v0.11.1 (2026-12-07)

**Documentation only - no code changes.**

- README: new **Add it with an AI coding agent** section. It contains a self-contained prompt to paste
  into Claude Code, Codex, Cursor, ggcode, Copilot, ... so the agent integrates the debug agent into
  your own project (embedded starter mode first; javaagent mode as the no-code-change alternative).
- Install snippets updated to 0.11.1.

### v0.11.0 (2026-12-07)

**New tools** (read-only, embedded and javaagent modes): `get_resource_limits`, `get_tcp_connection_states`
and `get_active_requests` for incident triage (container CPU/memory limits and throttling, TCP socket states,
HTTP requests in flight); `get_http_client_config` and `get_dns_info` for outbound client defaults and DNS
resolver diagnostics. README tool tables were reconciled with the registry (250 -> 255 tools).

**Fixes:**
- javaagent mode never injected the Spring ApplicationContext into the Event, BeanGraph, ThreadPool, Tls,
  OpenApi and WatchPoint inspectors, so every context-backed tool failed inside a real Spring app.
- ToolExecutor answers `x is required` instead of throwing a NullPointerException for missing required
  parameters, and tools no longer leak Java exception class names (79 sites).
- LogInspector loads without Logback on the classpath.
- The launcher prints the bound port (`port=0` used to show `0`) and an actionable message when the port is taken.
- An offered-tools smoke test now executes every tool the way the engine does.

### v0.10.0 (2026-12-06)

**Security hardening (breaking):**
- The agent UI and `/api/*` can require an API key (`debug-agent.api-key` / `DEBUG_AGENT_API_KEY`);
  CORS becomes same-origin only once a key is set. Starting without a key logs a warning.
- Request body limit, per-IP rate limit on `/api/chat`, session cap/TTL and history cap
  (`debug-agent.max-body-bytes`, `rate-limit-per-minute`, `max-sessions`, `session-ttl-seconds`,
  `max-history-messages`).
- **Troubleshooting is read-only by default.** Watch points, `trigger_gc`, `dump_heap`,
  `evict_cache`, `invoke_bean_method`, `invoke_mbean_operation`, `invalidate_session` and
  `test_cassandra_query` are hidden and refused until `debug-agent.allow-mutating-tools=true`
  (`DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true`). Non-safe HTTP methods through the endpoint-testing
  tools are refused in the same way.
- `compare_endpoints` only sends to loopback hosts or hosts in `debug-agent.endpoint-allowed-hosts`
  (`DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS`); previously it accepted any URL (SSRF).
- Tool failures, including `Error`s, are reported as a result instead of failing the request.

### v0.9.0 (2025-06-26)

**New Features:**
- **Javaagent mode** — Attach the AI debugging agent to any Spring Boot app with `java -javaagent:agent.jar -jar app.jar`. Zero code changes required.
  - Separate HTTP server on port 9900 (no conflict with app)
  - Child ClassLoader isolation with package relocation (zero interference)
  - All 246+ tools available, auto-detected based on classpath
  - Configuration via agent args, system properties, or env vars
  - Graceful degradation: JVM-only tools if Spring context unavailable, error events if LLM key missing
  - New module: `javaagent/` with standalone fat JAR (~7 MB)
- **Non-retriable error detection** — `insufficient_quota`, `invalid_api_key`, `model_not_found`, `context_length_exceeded` errors are no longer retried (permanent failures)

**Improvements:**
- SSE error handling: `done` event now always sent after `error` event
- `tool_result` SSE format aligned with embedded mode

---

## License

MIT
