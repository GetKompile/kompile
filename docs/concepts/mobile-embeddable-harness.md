---
title: Embeddable AOT Mobile Harness (Android & iOS)
description: Embed Kompile's ahead-of-time compiled native harness (Android .so and iOS XCFramework) directly inside your own mobile or native apps through the stable 14-function kmh_* C ABI.
---

# Embeddable AOT Mobile Harness (Android & iOS)

Kompile compiles its real CLI harness ahead of time (AOT) into standalone native libraries for **Android (`libkompile_harness_android.so`)** and **iOS (`kompile-harness-ios-arm64.xcframework`)** behind a small, stable **14-function C ABI (`kompile_harness.h`)**.

Instead of rebuilding provider authentication, OAuth flows, streaming chat loops, persistent memory, pinned-TLS peer sync, enforcers, slash commands, integrations, channels, or transcript storage inside every mobile or desktop app, you can **embed the exact same Kompile harness directly in your own application** — with **zero JVM, zero Spring, zero SQLite/ND4J coupling, and zero Gluon**.

```mermaid
flowchart LR
    APP["Your Native Application\n(Android Kotlin/JNI · iOS Swift/Obj-C · C/C++)"] <-->|"14-function kmh_* C ABI\nUTF-8 JSON · Single Dedicated OS Thread"| AOT["Embedded AOT Kompile Harness\n• Provider Auth & Interactive OAuth\n• Streaming Chat & Slash Commands\n• Persistent Memory, Skills, Roles & Transcripts\n• Pinned-TLS Peers, Peer Chats & Sources\n• Enforcers, Hooks, Insights, Storage/GC\n• Integrations, Channels & Audio Streams"]
    AOT <-->|"Poll-Based hostTools Bridge\n(Zero Reverse C Callbacks)"| HOST["Optional Host-App Capabilities\n• On-Device Local LLM Runtime\n• On-Device .kgraph Reasoning\n• Native Device APIs & Local DBs"]
    AOT <-->|"HTTPS (Device CA PEM)\n& Pinned Mutual TLS"| NET["Cloud Providers, Remote MCP\n& Paired Desktop Kompile Peers"]
```

---

## Why Embed the AOT Harness?

- **One harness across desktop, server, and mobile:** Your mobile or native app gets full parity with Kompile's desktop harness — sessions, slash commands, context compaction, provider/OAuth switching, persistent memory, pinned-TLS peer federation, unified sources, enforcers, insights, storage management, integrations, channels, and audio streaming — without re-implementing any of it in Kotlin or Swift.
- **No runtime bloat or heavy dependencies:** Built with stock Oracle GraalVM 21 Native Image (`--shared --no-fallback`) with no JVM, no Spring, no Gluon, and no bundled HTTP/LLM runtime bloat.
- **Clean decoupling from on-device accelerators:** Because host-provided tools run over a simple poll-based JSON queue (`hostTools` + `kmh_chat_tool_result`), you can pair the embedded harness with separate on-device local LLM inference or on-device `.kgraph` reasoning libraries — or expose your own app's native features — without linking those runtimes together.
- **Safe FFI boundary:** Zero reverse C-to-Java callbacks. Every streaming token, thinking delta, tool call, and host-tool request drains cleanly from `kmh_chat_poll(...)` on a single host-owned OS thread.

---

## Supported Platforms & Release Artifacts

Prebuilt AOT harness archives — alongside standalone installable **`kompile-chat-local`** mobile apps (Android Vulkan & Pixel Tensor G3 APKs and iOS ARM64 Metal `.xcarchive`) and standalone **`kompile-graph-reasoning-local`** mobile reasoning SDKs — are published on [GitHub Releases](https://github.com/GetKompile/kompile/releases). See **[Docker, GPU Compose & Mobile Phone Harnesses](/getting-started/docker#_5-mobile-phone-harnesses-android-ios)** for direct download links and `adb install` instructions.

### 1. Android ARM64 (`arm64-v8a`, Android API 28+)

```text
kompile-cli-mobile-aot-<version>-android-arm64.zip
kompile-cli-mobile-aot-<version>-android-arm64.zip.sha256
```

Inside the archive:

```text
jni/arm64-v8a/libkompile_harness_android.so   # AArch64 ELF shared library (API 28+, 16 KiB aligned)
include/kompile_harness.h                     # Stable kmh_* C ABI header (ABI v1)
metadata/build.properties                     # Target ABI, Android API level, and ABI version
bin/verify-android-ndk.sh                     # Fail-closed ELF / SONAME / export / DT_NEEDED verifier
```

Verified automatically before packaging:
- **Target & Android 15+ page alignment:** `ELF64` `DYN` `AArch64` (`arm64-v8a`), Android API 28+, every `PT_LOAD` segment aligned to `0x4000` (16 KiB).
- **Hardening:** `GNU_RELRO`, `BIND_NOW`, no `RPATH`/`RUNPATH`, no `TEXTREL`, explicit SONAME `libkompile_harness_android.so`.
- **Minimal bionic linkage:** `DT_NEEDED` locked to `libc.so`, `libdl.so`, `liblog.so`, `libm.so`, and `libz.so`.
- **Strict symbol surface:** Only the 14 `kmh_*` C ABI functions are exported.

### 2. iOS ARM64 (`iphoneos` + `iphonesimulator`, iOS 16+)

```text
kompile-harness-ios-arm64.xcframework
```

- Bundles both **device (`iphoneos` `arm64`)** and **Apple Silicon simulator (`iphonesimulator` `arm64`)** slices with `kompile_harness.h` and a Swift-ready module map.
- Built on Apple Silicon macOS using stock Oracle GraalVM 21 Native Image (`kompile-cli/kompile-cli-mobile-aot/build-ios-xcframework.sh`, zero Gluon).
- Drops directly into Xcode / XcodeGen projects (`Frameworks/`) so Swift apps call the exact same `kmh_*` C ABI without implementing a Swift HTTP/OAuth/MCP client.

---

## The 14-Function `kmh_*` C ABI (`kompile_harness.h`)

Every exported function uses plain C types and UTF-8 JSON strings:

| Group | Function | Purpose |
| --- | --- | --- |
| **Isolate** | `int kmh_abi_version(graal_isolatethread_t* thread)` | Returns ABI version (`1`). |
| | `graal_isolatethread_t* kmh_create_isolate(void)` | Creates the AOT isolate and attaches the calling OS thread. |
| | `graal_isolatethread_t* kmh_attach_thread(graal_isolate_t* isolate)` | Attaches another OS thread to an existing isolate. |
| | `int kmh_detach_thread(graal_isolatethread_t* thread)` | Detaches a previously attached thread. |
| | `int kmh_tear_down_isolate(graal_isolatethread_t* thread)` | Tears down the isolate cleanly on shutdown. |
| **Engine** | `int kmh_init(thread, const char* user_home, const char* work_dir, const char* ca_certs_pem)` | Initializes the harness rooted at `user_home` (where `.kompile` lives), sets `work_dir`, and installs the device CA PEM bundle for HTTPS. Returns `0` on success, `-1` on error. |
| | `int kmh_shutdown(thread)` | Cancels active turns and shuts down the harness engine. |
| **Sync RPC** | `char* kmh_call(thread, const char* method, const char* params_json)` | Synchronous JSON-RPC call returning `{"ok":true,...}` or `{"ok":false,"error":...}`. |
| **Streaming Chat** | `char* kmh_chat_start(thread, const char* params_json)` | Starts an async streaming chat turn; returns `{"ok":true,"turnId":"...","sessionId":"..."}`. |
| | `char* kmh_chat_poll(thread, const char* turn_id, int64_t timeout_ms)` | Drains queued turn events (blocks up to `timeout_ms`, capped at 15,000 ms) and reports `finished`. |
| | `char* kmh_chat_tool_result(thread, const char* turn_id, const char* call_id, const char* result_json, int is_error)` | Supplies the host app's result for a `host_tool_call` event. |
| | `char* kmh_chat_cancel(thread, const char* turn_id)` | Cancels an in-flight turn and unblocks any pending host tool call. |
| **Errors & Memory** | `char* kmh_last_error(thread)` | Returns the thread-local last error string. |
| | `void kmh_free(thread, char* ptr)` | Frees any `char*` returned by `kmh_*`. |

### Four Rules Every Host App Must Follow

1. **Keep `graal_isolatethread_t*` thread-affine.** Never pass an isolate thread pointer created on Thread A to calls running on Thread B. Funnel all `kmh_*` calls through one dedicated OS thread (for example, a single-thread executor on Android or a dedicated serial thread on iOS).
2. **Always free returned strings with `kmh_free(thread, ptr)`.** Every `char*` returned by `kmh_call`, `kmh_chat_*`, or `kmh_last_error` lives in isolate-managed memory — never pass it to system `free()`.
3. **Pass the device's CA PEM bundle into `kmh_init`.** The AOT binary does not embed a stale CA bundle. Passing concatenated X.509 PEM certificates in `ca_certs_pem` configures HTTPS trust for cloud providers, while pinned-TLS Kompile peers continue verifying explicit SHA-256 certificate fingerprints independently.
4. **Drive streaming and host tools through the poll loop.** There are no reverse C callbacks: poll `kmh_chat_poll`, render `text`/`thinking`/`phase` deltas, execute any `host_tool_call` locally in your app, and reply via `kmh_chat_tool_result`.

---

## Minimal C Lifecycle Walkthrough

```c
#include "kompile_harness.h"
#include <stdio.h>

int run_mobile_harness(const char* user_home, const char* work_dir, const char* ca_pem) {
    graal_isolatethread_t* thread = kmh_create_isolate();
    if (!thread) return 1;

    if (kmh_abi_version(thread) != 1) {
        kmh_tear_down_isolate(thread);
        return 2;
    }

    if (kmh_init(thread, user_home, work_dir, ca_pem) != 0) {
        char* err = kmh_last_error(thread);
        fprintf(stderr, "kmh_init failed: %s\n", err ? err : "unknown");
        kmh_free(thread, err);
        kmh_tear_down_isolate(thread);
        return 3;
    }

    // 1. Inspect harness status via sync JSON-RPC
    char* status = kmh_call(thread, "status", "{}");
    printf("status: %s\n", status);
    kmh_free(thread, status);

    // 2. Start a streaming chat turn and expose a custom host-side tool to the model
    const char* start_params =
        "{"
        "\"message\":\"Summarize my synced notes and check device battery status.\","
        "\"provider\":\"anthropic\","
        "\"model\":\"claude-sonnet-4-6\","
        "\"enableTools\":true,"
        "\"includeMemory\":true,"
        "\"hostTools\":[{"
          "\"name\":\"device_battery\","
          "\"description\":\"Read current device battery level and charging state.\","
          "\"inputSchema\":{\"type\":\"object\",\"properties\":{}}"
        "}]"
        "}";

    char* started = kmh_chat_start(thread, start_params);
    // Parse "turnId" from `started` in your host JSON library, then free:
    kmh_free(thread, started);

    // 3. Poll kmh_chat_poll(thread, turn_id, 250) until finished == true:
    //    - {"type":"phase","phase":"preparing"|"generating"|"tools"|"continuing"}
    //    - {"type":"text","delta":"..."}
    //    - {"type":"thinking","delta":"..."}
    //    - {"type":"tool_call","callId":"...","tool":"...","argsJson":"..."}
    //    - {"type":"host_tool_call","callId":"...","tool":"device_battery","argsJson":"{}"}
    //        -> run locally in your app, then call:
    //           kmh_chat_tool_result(thread, turn_id, call_id, "{\"percent\":82}", 0)
    //    - {"type":"tool_result","callId":"...","tool":"...","output":"...","isError":false}
    //    - {"type":"done","text":"...","elapsedMs":1234,"inputTokens":...,"outputTokens":...}
    //    - {"type":"error","error":"...","statusCode":...}

    kmh_shutdown(thread);
    kmh_tear_down_isolate(thread);
    return 0;
}
```

---

## Capabilities Available Over `kmh_call`

All non-streaming harness operations use `kmh_call(thread, method, params_json)` and return JSON with `"ok": true | false`:

| Domain | Methods | What Your App Gets Out of the Box |
| --- | --- | --- |
| **Health & Config** | `health`, `status`, `config.get`, `config.set` | Harness home, work dir, installed CA cert count, active provider/model/credential, and default memory settings. |
| **Auth & Providers** | `auth.status`, `auth.api_key`, `auth.switch`, `auth.logout`, `auth.oauth_start`, `auth.oauth_poll`, `auth.oauth_reply`, `auth.oauth_cancel`, `auth.client_set`, `auth.client_remove`, `providers.list`, `providers.models` | API keys, interactive poll/reply OAuth flows (no desktop browser/terminal needed), provider switching, and live model discovery. |
| **Sessions, Commands & Compaction** | `sessions.list`, `sessions.read`, `sessions.rename`, `sessions.delete`, `sessions.clear_context`, `sessions.state_get`, `sessions.state_set`, `command.catalog`, `command.execute`, `chat.capabilities`, `chat.context_budget`, `chat.compact` | Full transcript persistence, slash command catalog & execution, context-budget inspection, and conversation compaction. |
| **Memory, Skills & Roles** | `memory.execute`, `skills.list`, `skills.save`, `skills.delete`, `skills.expand`, `roles.list`, `roles.save`, `roles.delete`, `roles.set_active` | Persistent typed memories, reusable `/skill` templates, and active system-prompt roles. |
| **Peers, Peer Chats & Host Control** | `peer.execute` | Pinned-TLS pairing with desktop/server Kompile peers, syncing memories/skills/sessions, browsing remote **Peer Chats** transcripts, and opt-in fail-closed desktop host-control bridges. |
| **Unified Sources, Blobs & Remote MCP** | `sources.execute`, `blob.list`, `blob.add`, `blob.remove`, `blob.test`, `mcp.list`, `mcp.add`, `mcp.remove`, `plugins.list` | Pull shared rules, skills, and catalogs from registered sources/S3/R2 blob stores, attach remote SSE/Streamable HTTP MCP servers, and inspect built-in extensions. |
| **Guardrails, Budgets & Automation** | `settings.enforcers_get/set`, `settings.hooks_get/mutate`, `settings.permissions_get/set`, `settings.subagents_get/set`, `settings.failover_get/set`, `settings.autocompact_get/set`, `reminders.*`, `loops.*`, `queue.*` | Configure Enforcer rules, tool hooks, permissions, subagent caps, failover ladders, auto-compaction, reminders, scheduled loops, and queued turns. |
| **Insights, Cost & Tasks/Logs** | `insights.query`, `insights.config_get/set`, `insights.cost`, `insights.usage`, `insights.dashboard`, `metrics.summary`, `tasks.todos`, `tasks.progress`, `tasks.timeline`, `subagents.manage`, `subagents.breakdown`, `logs.list`, `logs.read` | Usage/cost reports, dashboards, session metrics, task lists, progress reports, activity timelines, and log viewing. |
| **Integrations & Messaging Channels** | `integrations.*`, `channels.*` | Configure Obsidian, ERP, and workspace integrations plus messaging channels (including Telegram pairing & diagnostics). |
| **Storage & Disk GC** | `storage.overview`, `storage.browse`, `storage.gc`, `storage.config_get/set`, `storage.log_retention_set`, `storage.caches_clear`, `storage.tmp_clear`, `storage.session_tmp_clear` | Inspect on-device `.kompile/` storage usage and run safe garbage collection. |
| **Real-Time Audio Streaming** | `audio.stream_start`, `audio.stream_poll`, `audio.stream_cancel` | Poll-based real-time audio synthesis streaming over the same C ABI. |

---

## Built-In Tools + Host-Side Tool Bridge (`hostTools`)

When `enableTools` is `true` in `kmh_chat_start`:

- **Built-in harness tools** run directly inside the AOT isolate: `memory`, `peer`, `sources`, `webfetch`, and `websearch`.
- **Host-provided tools** are declared via `hostTools` (`name`, `description`, `inputSchema`) on `kmh_chat_start`. When the model invokes a host tool, the isolate emits a `host_tool_call` event (`callId`, `tool`, `argsJson`) and waits up to 60 seconds for your app to execute it and call `kmh_chat_tool_result(thread, turnId, callId, resultJson, isError)`.

This lets your application cleanly bridge **any native capability** into the agent loop without modifying the harness library:
- **On-device `.kgraph` reasoning** (separate native graph-reasoning library)
- **On-device local LLM inference** (separate mobile accelerator runtime)
- **App-specific native APIs** (local SQLite/CoreData records, health/sensor data, camera/files, internal business services)

---

## Reference Integration Patterns

Kompile's own mobile reference app (`kompile-chat-local`) embeds the AOT harness on both Android and iOS using four simple building blocks you can mirror in your own app:

### Android (Kotlin + JNI)
1. **Thin JNI bridge (`libjnikompile_harness.so`)** — wraps the 14 `kmh_*` C functions into JNI calls, copying returned UTF-8 buffers into `jstring` and calling `kmh_free(thread, res)` immediately (compiled 16 KiB page-aligned and linked against `libkompile_harness_android.so`).
2. **Export `AndroidCAStore` to PEM** — reads `KeyStore.getInstance("AndroidCAStore")`, base64-encodes trusted `X509Certificate` entries into PEM blocks, and passes them to `kmh_init`.
3. **Single-thread isolate owner** — funnels every `kmh_*` call through one dedicated single-thread executor so `graal_isolatethread_t*` never crosses OS threads.
4. **Optional isolated Android process (`android:process=":kompile_harness"`)** — hosts the AOT isolate in its own process behind IPC so the harness heap and lifecycle stay completely isolated from your UI and any on-device ML accelerators.

### iOS (Swift + XCFramework)
1. **Link `kompile-harness-ios-arm64.xcframework`** — add the XCFramework (`iphoneos` + `iphonesimulator` slices) to your Xcode / XcodeGen target so Swift imports the `kmh_*` C header directly with zero third-party networking or runtime dependencies.
2. **Dedicated serial thread owner** — create the isolate on one long-lived OS thread and dispatch every `kmh_call` and `kmh_chat_*` invocation onto that thread, freeing every returned `UnsafeMutablePointer<CChar>` with `kmh_free`.
3. **Device CA trust + app-owned storage** — root `user_home` and `work_dir` inside your app's Application Support container and pass trusted PEM root certificates to `kmh_init`.
4. **Optional companion frameworks** — pair with on-device `.kgraph` reasoning (`kompile-reasoning-ios-arm64.xcframework`) and on-device local LLM execution (`sdx-llm-ios.xcframework`) over `hostTools` while keeping the harness cleanly decoupled.

---

## Building From Source

### Android ARM64 SDK ZIP (Linux x86\_64 host with Oracle GraalVM 21 + Android NDK r28b)

```bash
# 1. Install the pure-Java closure (no ND4J, Spring, or desktop native deps)
mvn -B install -pl kompile-cli/kompile-cli-mobile-aot -am -DskipTests -Dkompile.skip.native=true

# 2. Cross-compile, verify ELF/16 KiB/ABI invariants, and package the android-arm64 ZIP
mvn -B package -pl kompile-cli/kompile-cli-mobile-aot -DskipTests \
  -Dkompile.mobile.harness.aot=true \
  -Dmobile.harness.android.ndk="$ANDROID_NDK_ROOT" \
  -Dmobile.harness.graalvm.home="$GRAALVM_HOME" \
  -Dmobile.harness.android.api=28
```

### iOS ARM64 XCFramework (Apple Silicon macOS with Oracle GraalVM 21 + Xcode 16+)

```bash
bash kompile-cli/kompile-cli-mobile-aot/build-ios-xcframework.sh \
  --graalvm-home "$GRAALVM_HOME"
```

---

## Related Docs

- **[Underneath the Hood: How the Engine Works](/under-the-hood/)** — engine, compiler, MCP server, and system infrastructure overview
- **[How the Local Runtime Works](/local-models/runtime-architecture)** — Kompile's unified local runtime across desktop and mobile
- **[CLI Harness (TUI & Config)](/concepts/cli-harness)** · **[Web Harness](/concepts/web-harness)** — desktop terminal and browser surfaces sharing the exact same harness core
- **[Peers & Sources](/concepts/peers-and-sources)** — pairing mobile apps with desktop/server Kompile peers over pinned TLS
- **[Security & Permissions](/concepts/security-and-permissions)** — trust boundaries, credential storage, and permission defaults
