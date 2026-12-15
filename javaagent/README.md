# Spring Debug Agent — Javaagent Mode

Run the AI debugging agent on **any Spring Boot application** with zero code changes — just add a JVM flag:

```bash
java -javaagent:spring-debug-agent-javaagent.jar -jar your-app.jar
```

The agent starts on a **separate port** (default 9900) and never interferes with the host application.

## Quick Start

### 1. Get the javaagent JAR

Download the released JAR (attached to every GitHub release), or build it from source:

```bash
curl -L -o spring-debug-agent-javaagent.jar \
  https://github.com/topcheer/spring-debug-agent/releases/download/v0.18.1/spring-debug-agent-javaagent.jar

# or build from source
cd spring-debug-agent
mvn install -pl agent -Dgpg.skip=true -DskipTests -q
mvn package -pl javaagent -Dgpg.skip=true -DskipTests -q
# Output: javaagent/target/spring-debug-agent-javaagent.jar (~7 MB)
```

### 2. Attach to any Spring Boot app

```bash
# Minimal: just pass the LLM API key
java -javaagent:spring-debug-agent-javaagent.jar \
  -Ddebug-agent.llm.api-key=sk-your-key \
  -jar your-app.jar

# With a non-OpenAI provider (e.g., DeepSeek)
java -javaagent:spring-debug-agent-javaagent.jar \
  -Ddebug-agent.llm.base-url=https://api.deepseek.com/v1 \
  -Ddebug-agent.llm.api-key=sk-your-key \
  -Ddebug-agent.llm.model=deepseek-chat \
  -jar your-app.jar
```

### 3. Open the chat UI

```
http://localhost:9900
```

## Configuration

All settings can be provided via agent args, system properties (`-D`), or environment variables. Priority: agent args > system properties > environment variables.

| Setting | System Property | Env Var | Default |
|---------|----------------|---------|---------|
| Agent enabled | `debug-agent.enabled` | `DEBUG_AGENT_ENABLED` | `true` |
| Runtime switch (opt in to switching the agent on and off while it runs) | `debug-agent.runtime-toggle` | `DEBUG_AGENT_RUNTIME_TOGGLE` | `false` |
| Switch file polled once a second with the runtime toggle on (trimmed, case-insensitive `true`/`false`, `1`/`0`, `yes`/`no`, `on`/`off`, `enabled`/`disabled`; a missing or unparsable file keeps the last state; empty = none) | `debug-agent.enabled-file` | `DEBUG_AGENT_ENABLED_FILE` | *(empty)* |
| Agent HTTP port | `debug-agent.port` | `DEBUG_AGENT_PORT` | `9900` |
| Agent HTTP bind address (empty = all interfaces; `127.0.0.1` = loopback only) | `debug-agent.host` | `DEBUG_AGENT_HOST` | *(all interfaces)* |
| LLM API key | `debug-agent.llm.api-key` | `LLM_API_KEY` or `OPENAI_API_KEY` | — |
| LLM base URL | `debug-agent.llm.base-url` | `LLM_BASE_URL` | `https://api.openai.com/v1` |
| LLM model | `debug-agent.llm.model` | `LLM_MODEL` | `gpt-4o` |
| LLM temperature | `debug-agent.llm.temperature` | `LLM_TEMPERATURE` | `0.3` |
| Max tokens | `debug-agent.llm.max-tokens` | `LLM_MAX_TOKENS` | `4096` |
| Max tool rounds | `debug-agent.llm.max-tool-rounds` | `LLM_MAX_TOOL_ROUNDS` | `25` |
| **Agent API key** (protects the UI and `/api/*`) | `debug-agent.api-key` | `DEBUG_AGENT_API_KEY` | *(empty = no auth)* |
| CORS origin (with a key set, `*` = same-origin only) | `debug-agent.cors-origin` | `DEBUG_AGENT_CORS_ORIGIN` | `*` |
| Session cap (least-recently-active evicted; `0` = unlimited) | `debug-agent.max-sessions` | `DEBUG_AGENT_MAX_SESSIONS` | `200` |
| Session TTL seconds (`0` = never) | `debug-agent.session-ttl-seconds` | `DEBUG_AGENT_SESSION_TTL_SECONDS` | `3600` |
| Stored messages per session (`0` = unlimited) | `debug-agent.max-history` | `DEBUG_AGENT_MAX_HISTORY` | `100` |
| POST body limit in bytes (`0` = unlimited) | `debug-agent.max-body-bytes` | `DEBUG_AGENT_MAX_BODY_BYTES` | `1048576` |
| `POST /api/chat` per client IP per minute (`0` = unlimited) | `debug-agent.rate-limit-per-minute` | `DEBUG_AGENT_RATE_LIMIT` | `60` |
| Extra trusted proxy IPs/CIDRs for `X-Forwarded-For` (comma-separated; `;` in agent args) | `debug-agent.trusted-proxies` | `DEBUG_AGENT_TRUSTED_PROXIES` | *(empty = loopback & private ranges)* |
| Per-tool execution timeout backstop in seconds (heavy tools declare their own limit, e.g. `dump_heap` 120s) | `debug-agent.tool-timeout-seconds` | `DEBUG_AGENT_TOOL_TIMEOUT_SECONDS` | `30` |
| Budget in characters for one serialized tool result (integers clamp to `1000`..`100000`; unset, empty or non-integer gives `12000`; over the budget the result is trimmed into valid JSON and marked `"truncated": true`) | `debug-agent.tool-result-max-chars` | `DEBUG_AGENT_TOOL_RESULT_MAX_CHARS` | `12000` |
| Allow tools that change state (watch points, GC, cache eviction, bean/MBean invocation, ...) | `debug-agent.allow-mutating-tools` | `DEBUG_AGENT_ALLOW_MUTATING_TOOLS` | `false` |
| Extra hosts `compare_endpoints` may call besides loopback (comma-separated, exact match) | `debug-agent.endpoint-allowed-hosts` | `DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS` | *(empty = loopback only)* |
| Seconds between flight-recorder samples for `get_metric_trends` / `get_metric_history` (720 kept; `0` disables, other values outside `1..3600` mean `10`) | `debug-agent.metrics-interval-seconds` | `DEBUG_AGENT_METRICS_INTERVAL_SECONDS` | `10` |

Agent args for the same settings: `allow-mutating-tools=true`,
`endpoint-allowed-hosts=staging.example.com;10.0.0.5`, and
`trusted-proxies=203.0.113.10;198.51.100.0/24`, `tool-timeout-seconds=30`, and
`tool-result-max-chars=12000` (agent args are comma-tokenised, so lists
use `;` there; the `-D` and env forms take a comma list). When deployed behind a public reverse proxy,
add the proxy's IP or CIDR to `trusted-proxies` / `DEBUG_AGENT_TRUSTED_PROXIES`, otherwise all clients
are counted under the proxy's address and share one rate-limit quota. The flight-recorder cadence as an agent
arg is `metrics-interval-seconds=5`; the runtime switch as agent args is `runtime-toggle=true,enabled-file=/etc/myapp/debug-agent.enabled`
(see [Switching the agent on and off at runtime](../README.md#switching-the-agent-on-and-off-at-runtime)).

### Flight recorder

The flight recorder (`get_metric_trends`, `get_metric_history` — see the
[main README](../README.md#metric-history--flight-recorder-metrichistoryinspector--2-tools)) starts at
`premain`, before the host application boots, so the JVM start-up is in the history too; its daemon
sampler thread and ring buffer are shared with the tools the launcher registers later. The host's
requests do not pass through `RequestCaptureFilter` in this mode, so the request metrics are reported as
`unavailable_metrics`; JVM metrics, the GC counters and the ERROR log rate (Logback) are measured.

### Troubleshooting is read-only by default

Only read-only tools are offered to the model — the same gate as the embedded mode. Mutating tools
(setting, removing and field watch points, `trigger_gc`, `dump_heap`, `evict_cache`,
`invoke_bean_method`, `invoke_mbean_operation`, `invalidate_session`, `test_cassandra_query`) are hidden
from the tool list and refused with a `disabled` error until
`allow-mutating-tools=true` / `-Ddebug-agent.allow-mutating-tools=true` /
`DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true`. Endpoint testing still works for `GET`/`HEAD`/`OPTIONS` and
only ever targets the app's own `localhost` port; `compare_endpoints` sends only to loopback hosts
or hosts in `endpoint-allowed-hosts` / `DEBUG_AGENT_ENDPOINT_ALLOWED_HOSTS`. Starting without
`DEBUG_AGENT_API_KEY` logs a one-line warning (once per JVM, through the host app's logger) when the
agent boots; it does not change behaviour.

> **Upgrade note (breaking):** before this change the mutating tools above were
available by default. After upgrading they are hidden from the model and refused
with a `disabled` error; calls with `POST`/`PUT`/`PATCH`/`DELETE` through the
endpoint-testing tools are refused in the same way. Set
`DEBUG_AGENT_ALLOW_MUTATING_TOOLS=true` to restore the previous behaviour.

### Security in production

By default the agent has **no authentication** and allows any origin — never expose that on
a reachable port. The agent's HTTP server is on its **own port** (default 9900), so the host
application's security configuration does not protect it; set an agent API key instead:

```bash
export DEBUG_AGENT_API_KEY=$(openssl rand -hex 32)
java -javaagent:spring-debug-agent-javaagent.jar -jar your-app.jar

# or explicitly (note: api-key= / debug-agent.llm.api-key is the LLM key, not this one)
java -javaagent:spring-debug-agent-javaagent.jar=agent-api-key="$DEBUG_AGENT_API_KEY" -jar your-app.jar
java -Ddebug-agent.api-key="$DEBUG_AGENT_API_KEY" -javaagent:spring-debug-agent-javaagent.jar -jar your-app.jar
```

With a key set, present it as `Authorization: Bearer <key>`, `X-API-Key: <key>`, or open the
UI as `http://localhost:9900/?api_key=<key>` (the page then sends it as a Bearer header).
CORS becomes same-origin only unless `debug-agent.cors-origin` names an explicit origin.
`POST /api/chat` is rate-limited per client IP (first `X-Forwarded-For` hop when behind a
proxy — only trust it behind one you control), request bodies are capped at 1 MiB, and the
in-memory session table is bounded. `DEBUG_AGENT_ENABLED=false` (or `-Ddebug-agent.enabled=false`)
starts nothing at all. Do not combine it with `runtime-toggle=true`: the server would then start behind
a closed gate that cannot be reopened (it answers 404 for good). To start switched off, leave `enabled`
at its default and create the switch file with `false` before starting (see
[Switching the agent on and off at runtime](../README.md#switching-the-agent-on-and-off-at-runtime)).

Compact form for `-javaagent:`:

```bash
java -javaagent:agent.jar=port=9900,api-key=sk-xxx,model=gpt-4o -jar app.jar
```

## How It Works

### Architecture

```
JVM Startup
  │
  ├─ premain()                          ByteBuddy intercepts SpringApplication.run()
  │   ├─ Start flight recorder            MetricRecorder samples every metrics-interval-seconds (daemon thread)
  │   ├─ Install SpringRunAdvice         Capture ApplicationContext return value
  │   └─ Start watcher thread (daemon)   Poll for context availability
  │
  └─ Watcher thread (once context ready)
      ├─ Create AgentClassLoader          Child-first CL for isolation
      ├─ AgentLauncher.init()             Load agent classes via child CL
      │   ├─ StandaloneInspectorFactory   Create all 261 tools from context
      │   └─ AgentHttpServer              Start JDK HttpServer on port 9900
      └─ Log "Ready!" message
```

### Isolation Guarantees

1. **Package relocation** — All agent classes relocated to `com.debugagent.internal.*` in the fat JAR. Zero classpath pollution. The exceptions are the JDK-only flight-recorder core (`com.debugagent.metrics`) and the runtime switch (`com.debugagent.RuntimeSwitch`), which stay un-relocated so that the recorder and the gate configured at `premain` and the tools and HTTP server the launcher starts later share one class, one buffer and one gate.
2. **Child-first ClassLoader** — Agent classes loaded from isolated CL; Spring/app types resolve through the parent (app) CL.
3. **No logging implementation** — Fat JAR excludes SLF4J implementations. Agent logs go through the host app's Logback/Log4j.
4. **Daemon threads** — All agent threads are daemon; JVM shutdown is never blocked.
5. **Silent failure** — Any agent initialization error is swallowed. The host app is **never** affected.

### Endpoints

| Endpoint | Method | Description |
|----------|--------|-------------|
| `GET /` | GET | Chat UI (single-page app) |
| `GET /api/health` | GET | Health status (mode, toolCount, llmConfigured) |
| `POST /api/chat` | POST | Chat with SSE streaming (`{message, sessionId}`) |
| `POST /api/clear` | POST | Clear conversation (`{sessionId}`) |

### SSE Events

| Event | Data | Description |
|-------|------|-------------|
| `content` | Text chunk | LLM response token |
| `tool_start` | Tool name | Tool invocation started |
| `tool_result` | `toolName: result` | Tool execution result |
| `error` | Error message | Error occurred |
| `done` | (empty) | Stream complete (always sent, even after error) |

## Embedded vs Javaagent

| Feature | Embedded (Maven dep) | Javaagent (-javaagent) |
|---------|---------------------|----------------------|
| Setup | Add dependency to pom.xml | Add JVM flag |
| Code changes | Add dependency | None |
| Port | App's port (e.g., :8080/agent) | Separate port (:9900) |
| UI path | `/agent` | `/` |
| Spring context | Full DI (auto-config) | Captured at runtime |
| Tools | All via auto-config | Same, manual init |
| Use case | Development / debugging | Production debug / zero-code |

Tested on JDK 17 and JDK 27: the javaagent captures the Spring context on both without any flag. It bundles
ByteBuddy 1.18.17 (class files up to Java 28); on a newer JVM add `-Dnet.bytebuddy.experimental=true` so that
classes loaded after a watch point is set can still be instrumented. If the `SpringApplication` transformation
ever fails, the agent says so on stderr (`[spring-debug-agent] Spring context interceptor could not transform ...`).

## Building from Source

```bash
# Build agent library first, then javaagent fat JAR
cd spring-debug-agent
mvn install -pl agent -Dgpg.skip=true -DskipTests -q
mvn package -pl javaagent -Dgpg.skip=true -DskipTests -q

# Verify the fat JAR
ls -lh javaagent/target/spring-debug-agent-javaagent.jar
unzip -p javaagent/target/spring-debug-agent-javaagent.jar META-INF/MANIFEST.MF
```

### Expected MANIFEST.MF

```
Premain-Class: com.debugagent.javaagent.JavaAgentBootstrap
Agent-Class: com.debugagent.javaagent.JavaAgentBootstrap
Can-Redefine-Classes: true
Can-Retransform-Classes: true
```

## Tested Configurations

- **Spring Boot 3.3.x** with 5+ starters (Web, Actuator, JDBC, Cache, H2)
- **Spring Boot 3.3.x** demo app with 28+ starters + 13 Docker services (ES, Redis, Mongo, Kafka, etc.)
- **DeepSeek API** (`deepseek-chat` model) — full chat + tool execution
- **OpenAI API** (`gpt-4o` model) — full chat + tool execution
- **No API key** — app starts normally, agent reports `llmConfigured: false`, chat returns graceful error

## License

MIT
