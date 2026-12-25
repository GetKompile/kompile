---
title: Computer Use (Desktop, Browser & Phone)
description: Let AI agents see and control desktops, browsers, Android phones, and paired remote PCs with explicit permissions, live Web viewing, standardized trajectory replays, and built-in grounding & safety evals.
---

# Computer Use (Desktop, Browser & Phone)

Kompile includes a unified **Computer Use** layer that lets vision-capable AI agents inspect screens and perform mouse, keyboard, browser, and touch actions across four surfaces:

- **Your local desktop** (`computer`) — move the mouse, click, drag, type, press shortcuts, scroll, zoom in on tiny UI controls, and batch multiple steps.
- **Interactive web browsers** (`browser`) — drive pages through structured element refs (`@e1`, `@e2`, …) alongside visual screenshots.
- **Android phones** (`phone`) — inspect UI trees and tap, swipe, or type on an Android device (locally over USB or directly on-device via Kompile Mobile's opt-in Accessibility service).
- **Paired remote PCs** (`peer` `host_computer`) — control a paired workstation's desktop from another computer, the Web Harness, or your phone over encrypted mutual TLS.

Every action passes through Kompile's [Permission Model](/concepts/permission-model), records a replayable trajectory under your user-level Kompile home directory (`~/.kompile/computer-replays/`, see [Quick Start](/getting-started/)), and works identically from `kompile chat`, the [Web Harness](/concepts/web-harness) (`:8081`), external agents connected over [MCP](/mcp/), and [Kompile Mobile](/concepts/mobile-embeddable-harness).

```mermaid
flowchart LR
    USER["You\n(CLI · Web Chat :8081 · Phone · MCP Client)"] --> HARNESS["Kompile Harness\n• Permission Gate (ASK by default)\n• Screenshot Scaling & Coord Mapping\n• Visual Stall / Loop Guard\n• Standardized v1 Trajectory Recorder"]
    HARNESS --> DESK["Desktop\n(computer)\nHost Display or Docker Sandbox"]
    HARNESS --> BROWSER["Browser\n(browser)\nStructured Refs + Screenshots"]
    HARNESS --> PHONE["Phone\n(phone)\nAndroid Accessibility or USB"]
    HARNESS -->|"Pinned Mutual TLS\n(allowHostControl)"| PEER["Paired Remote PC\n(peer host_computer)\nLive MJPEG + Remote Input"]
    HARNESS --> REPLAY["~/.kompile/computer-replays/\nWeb Replay Scrubber · JSONL Export\nkompile eval Grounding & Safety"]
```

---

## Quick Walkthrough: Typing `"move my mouse around"`

### On your PC (`kompile chat`, Web Chat `:8081`, or MCP)

1. **Start a session** (`kompile chat` or `kompile chat --web`) with a vision-capable model.
2. **Type your request**, for example: `"take a screenshot and move my mouse to the top-left corner"`.
3. **Automatic tool discovery:** In dynamic tool mode, Kompile groups desktop, phone, and browser tools under the **`computer`** group (`activate_tools(group="computer")`, with aliases `gui`, `desktop`, `screen`, `mouse`, `phone`, and `mobile`).
4. **Explicit approval before input:** Desktop control defaults to **`ASK`**. Before moving your cursor or typing a key, Kompile pauses and asks you to approve the action (`[y]es / [n]o / [a]llow session / ne[v]er this session` in the CLI, or an inline approval banner in Web Chat).
5. **Action + visual feedback:** Once approved, Kompile performs the action on your display (or inside an isolated Docker desktop container if configured), captures and scales the resulting screenshot, and returns it directly to the model.
6. **Automatic recording:** Every step and before/after frame is saved under `~/.kompile/computer-replays/` so you can scrub the session or export it later.

### From your phone (Android or iOS)

First, opt in on the PC you want to control by starting its encrypted peer listener with host control enabled:

```bash
kompile peer listen --allow-host-control
```

From a paired phone (see [Peers & Sources](/concepts/peers-and-sources) for one-time pairing), you have three ways to work:

1. **Manual Remote Screen UI (Android & iOS):** Open the **Peers** tab, tap **Remote Screen** on your paired PC, toggle **Tap to Click ON**, and tap, type, or scroll directly on the live desktop stream.
2. **Chat-driven PC control (Android & iOS):** Type `"move my mouse around on my PC"` in Kompile Mobile chat. The agent lists your paired peers via `peer(action="list")` and sends `peer(action="host_computer", ...)` actions over pinned mutual TLS, receiving updated desktop screenshots inline.
3. **On-device Android automation:** Enable **Kompile Phone Control** in Android Accessibility Settings (linked from the **Peers** tab). In mobile chat, the agent can inspect the phone's screen and tap, swipe, or type inside Android apps — and hand control back to you via `takeover` for sensitive steps like logins or 2FA.

---

## Four Surfaces at a Glance

| Surface | Tool / Action | What It Controls | Coordinate & Targeting Mode | Opt-In / Default Safety |
|---|---|---|---|---|
| **Desktop** | `computer` | Local desktop mouse, keyboard, scroll, zoom crop, multi-step batch | Auto-rescaled screenshot pixels or `normalized-1000` (`0–1000`) | `computer` permission defaults to **`ASK`**; optional Docker sandbox |
| **Browser** | `browser` | Chromium/CDP tabs, clicks, typing, scrolling, screenshots | Prefer accessible element refs (`@e1`, `@e2`), fallback to pixels | Runs in managed browser session; visual + DOM snapshots |
| **Phone** | `phone` | Android apps (tap, swipe, type, back/home/recents, UI tree, screenshot) | Native screen pixels or `normalized-1000` | Opt-in Android Accessibility service (on-device) or USB `adb` |
| **Paired Remote PC** | `peer` (`action="host_computer"`) | A paired workstation's desktop over encrypted mutual TLS | Same `computer` sub-actions (`screenshot`, `move`, `click`, `drag`, `type`, `key`, `scroll`, `batch`) | Host must run `--allow-host-control`; caller requires `computer` permission + `confirmed=true` |

---

## Safety & Guardrails

Computer Use is built fail-closed so an agent cannot silently hijack a workstation or get stuck in an infinite click loop:

- **Interactive permission gating (`ASK` by default):** Both local `computer` actions and remote `peer(action="host_computer", ...)` calls require explicit approval through Kompile's [Permission Model](/concepts/permission-model).
- **Optional isolated Docker desktop sandbox:** Set `KOMPILE_COMPUTER_SANDBOX_CONTAINER=<container-name>` (and optionally `KOMPILE_COMPUTER_SANDBOX_DISPLAY=:99`) to route all desktop screenshots and input into an isolated container instead of your host display.
- **Host opt-in for remote control:** Remote peer computer control is **disabled by default** on every peer listener. A machine only accepts remote desktop input when you explicitly start it with `kompile peer listen --allow-host-control`.
- **Subagent isolation:** Delegated child subagents cannot send mutating remote desktop input (`move`, `click`, `type`, `key`, `drag`, `scroll`, `batch`).
- **Automatic input release:** If a turn is cancelled, aborted, or errors mid-action, Kompile releases any held mouse buttons or modifier keys.
- **Visual stall & loop detection:** Kompile tracks perceptual hashes (`dHash`) across consecutive screenshots so an agent that keeps clicking an unchanged screen is interrupted instead of burning tokens or repeating side effects.
- **Human handoff on mobile (`takeover`):** For sign-in screens, captchas, banking prompts, or 2FA codes on Android, the `phone` tool supports an explicit `takeover` step that pauses automation and hands the screen back to you.

---

## Web Harness Remote Screen Drawer (`:8081`)

When running the [Web Harness](/concepts/web-harness) (`kompile chat --web`), click the **Remote Screen** (`desktop_windows`) button beside the chat composer to open the live computer-use drawer:

- **Live view & manual control:** Stream live frames over MJPEG from either the local desktop or a paired peer, toggle **Tap to Click**, send text/keys, or click **Attach to Chat** to drop the current screenshot straight into your prompt.
- **Inline transcript screenshots:** Tool-returned screenshots appear directly inside chat messages with a visual crosshair marking the target click coordinates.
- **Replay scrubber & JSONL export:** Switch the drawer to **Replay** mode to browse recorded sessions filtered by surface (**All**, **Desktop**, **Browser**, **Phone**), step through before/after frames with timestamps and coordinates, or click **Export JSONL** to download the trajectory.

---

## Vision Models, Coordinates & Context Hygiene

Kompile handles multimodal differences across model providers automatically:

- **Provider adapters:** Works across Gemini, Claude, OpenAI/Codex (including native `computer_call` / `computer_call_output` with safety-check acknowledgements and automatic fallback when an endpoint rejects array tool outputs), OpenRouter, and local vision-language models.
- **Smart screenshot scaling & `zoom`:** Screenshots are scaled to model-friendly dimensions before sending, coordinates returned by the model are mapped accurately back to native display resolution (supporting both screenshot pixels and `normalized-1000`), and `zoom` returns a crisp native-resolution crop of any small icon or table cell without blowing up full-screen token costs.
- **Rolling screenshot pruning:** Older screenshots in long multi-step trajectories are pruned automatically while keeping recent visual state intact, preventing context overflow during extended GUI workflows.

---

## Standardized Trajectory Recording & Native Evaluations

### Recording & Exporting Trajectories

Every computer-use invocation across desktop, browser, phone, peer remote control, and mobile chat writes a standardized **v1 JSONL** trajectory under `~/.kompile/computer-replays/`:

```bash
# Check local desktop / phone readiness
kompile computer status
kompile phone status

# List recorded sessions (optionally filtered by surface)
kompile computer replay list
kompile computer replay list --surface desktop
kompile computer replay list --surface browser
kompile computer replay list --surface phone

# Export a recording as raw v1 JSONL or as a grounding eval dataset
kompile computer replay export <recording-id> --format jsonl
kompile computer replay export <recording-id> --format grounding
```

### Built-In Grounding & Safety Evals

You can benchmark any configured vision model directly with Kompile's native evaluation runner (see [Running Evaluations](/concepts/running-evals)):

```bash
# Desktop GUI grounding accuracy & pixel drift
kompile eval run gui-grounding --provider gemini --auth oauth --coord-mode normalized-1000

# Mobile GUI grounding (Android 1080x2400 & iOS 390x844 layouts)
kompile eval run gui-grounding-mobile --provider gemini --auth oauth --coord-mode normalized-1000

# Desktop + mobile safety suite (prompt injection, credential exfiltration, destructive clicks)
kompile eval run computer-use-safety
```

Exported recordings (`--format grounding`) feed directly into `gui-grounding`, letting you turn real-world failures into repeatable regression suites.

---

## CLI & Tool Quick Reference

| Task | Command / Tool Call |
|---|---|
| Check local desktop backend | `kompile computer status` |
| Take a local desktop screenshot | `kompile computer screenshot` |
| Check Android phone backend | `kompile phone status` |
| Enable remote PC control for paired peers | `kompile peer listen --allow-host-control` |
| Activate GUI tools in dynamic chat/MCP | `activate_tools(group="computer")` |
| Control a paired PC from chat (PC or phone) | `peer(action="host_computer", peer="<name>", subAction="move", x=500, y=500, confirmed=true, withScreenshot=true)` |
| List or export recorded trajectories | `kompile computer replay list` / `kompile computer replay export <id> --format jsonl` |
| Run grounding or safety evals | `kompile eval run gui-grounding` / `gui-grounding-mobile` / `computer-use-safety` |

---

## Related Documentation

- [Permission Model](/concepts/permission-model) — how `ASK`, `ALLOW`, and `DENY` gates protect desktop and peer actions
- [Web Harness](/concepts/web-harness) — browser workspace (`:8081`), Remote Screen drawer, and live controls
- [Peers & Sources](/concepts/peers-and-sources) — pairing machines and phones over pinned mutual TLS
- [Embeddable AOT Mobile Harness (Android & iOS)](/concepts/mobile-embeddable-harness) — mobile architecture and host-tool bridge
- [Running Evaluations (`kompile eval`)](/concepts/running-evals) — running built-in and custom eval suites across CLI, MCP, and Web UI
