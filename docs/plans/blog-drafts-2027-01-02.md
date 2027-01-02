# Kompile & Konduit Signal-Driven Blog Drafts — 2027-01-02

> **Context:** Drafted during the 2027-01-02 PostHog & Portfolio Analytics cycle (`kourier-ksc-7147dc31`) in response to live signals: (1) `/concepts/computer-use` (70.8% scroll) + Jan 1 Web Harness deadlock-free live streaming (`ec24a2ebb`); (2) a 5-page Google organic French SameDiff/DSP session on `deeplearning4j.konduit.ai` + rising CUDA 11.6 / snapshots Discourse threads; and (3) `elthoria.getkompile.com`'s first Google organic hit on `/gm/vtt`.
>
> **Publishing Flow:** Publish canonically on [Kompile Substack](https://getkompile.substack.com/), then cross-post to [Kompile Medium](https://medium.com/kompile) with canonical URL pointing back to Substack and `utm_source=medium&utm_medium=blog`.

---

## Draft #1 (Substack + Medium — Dev Multimodal & Live Harness)

**Title:** Permission-Gated Computer Use Across Desktop, Browser, Phone, and Paired PCs — Without Blind Click Loops
**Suggested Substack Slug:** `permission-gated-computer-use-desktop-browser-phone`
**Primary CTAs:** [Computer Use Docs](https://docs.getkompile.com/concepts/computer-use?utm_source=substack&utm_medium=blog&utm_campaign=computer_use_2027) · [Desktop Apps](https://docs.getkompile.com/getting-started/desktop-apps?utm_source=substack&utm_medium=blog&utm_campaign=computer_use_2027)

Most computer-use demos break down the first time you point them at a real workstation. Either the agent clicks blindly in a loop when a dialog refuses to move, you have no clean way to stop a risky click before it fires, or you cannot audit what actually happened five minutes later.

In Kompile, **Computer Use** runs as one permission-gated layer across four surfaces:
- **Your local desktop (`computer`)** — mouse, keyboard, drag, scroll, and native-resolution `zoom` crops on small controls.
- **Interactive web browsers (`browser`)** — structured element refs (`@e1`, `@e2`, ...) paired with visual screenshots.
- **Android phones (`phone`)** — UI tree inspection and touch automation locally over USB or on-device via Kompile Mobile's opt-in Accessibility service, with explicit human `takeover` handoffs for sign-ins and 2FA.
- **Paired remote PCs (`peer host_computer`)** — remote desktop inspection and input over encrypted, pinned mutual TLS, disabled by default until you explicitly start a machine with `kompile peer listen --allow-host-control`.

### Fail-Closed Defaults That Make Daily Use Safe

Kompile keeps settings in two places on your machine: `~/.kompile/` holds personal defaults, provider sign-ins, and computer-use recordings, while `<project>/.kompile/` scopes memory, guardrails, and staged drafts to a single repository. Every Computer Use action passes through Kompile's permission gate:

1. **Interactive `ASK` approval by default:** Before moving your cursor or typing a key, Kompile pauses for explicit approval in your terminal (`kompile chat`) or inline in the local Web Harness (`:8081`).
2. **Optional Docker desktop sandbox:** Setting `KOMPILE_COMPUTER_SANDBOX_CONTAINER` routes screenshots and mouse/keyboard input into an isolated container instead of your host display.
3. **Visual stall & loop detection (`dHash`):** Kompile tracks perceptual hashes across consecutive frames so an agent clicking an unchanged screen is interrupted instead of burning tokens.
4. **Automatic input release + non-blocking live streaming:** Aborted or cancelled turns immediately release held mouse buttons and modifier keys, and the Web Harness streams live tool output and screenshots without blocking the composer.
5. **Standardized v1 JSONL replays:** Every desktop, browser, and phone step writes a replayable trajectory under `~/.kompile/computer-replays/` that you can scrub in the Web Harness Remote Screen drawer or export as a grounding evaluation dataset.

### Worked Example #1: 5-Minute Permission-Gated Browser & Desktop Replay Audit

```bash
# 1. Verify local desktop and browser readiness (read-only check)
kompile computer status

# 2. Optional: isolate desktop actions inside a Docker desktop sandbox
export KOMPILE_COMPUTER_SANDBOX_CONTAINER=my-desktop-sandbox
export KOMPILE_COMPUTER_SANDBOX_DISPLAY=:99

# 3. Launch the local Web Harness (:8081) in any project folder
cd /path/to/my-project
kompile chat --web
# In chat, ask: "Open https://docs.getkompile.com/getting-started/ in browser, take a snapshot, and check the top navigation links."
# Approve mutating actions at the inline ASK prompt.

# 4. Inspect and export your standardized v1 JSONL replay from ~/.kompile/computer-replays/
kompile computer replay list --surface browser
kompile computer replay export <recording-id> --format grounding
```

Try it on your own machine in under five minutes via [Kompile Computer Use](https://docs.getkompile.com/concepts/computer-use?utm_source=substack&utm_medium=blog&utm_campaign=computer_use_2027), or grab a native installer from [Kompile Desktop Apps](https://docs.getkompile.com/getting-started/desktop-apps?utm_source=substack&utm_medium=blog&utm_campaign=computer_use_2027).

---

## Draft #2 (DL4J / Konduit Bridge — SameDiff, DSP & Maven Migration)

**Title:** Inside SameDiff & DynamicShapePlan (DSP) in DL4J 1.0.0-Rewrite: Moving From Legacy `org.nd4j` / CUDA 11 to `org.eclipse.deeplearning4j` + CUDA 12
**Suggested Substack Slug:** `samediff-dsp-dl4j-rewrite-maven-cuda12`
**Primary CTAs:** [Konduit DL4J Consulting](https://www.konduit.ai/dl4j-consulting?utm_source=substack&utm_medium=blog&utm_campaign=dl4j_samediff_dsp) · [DL4J 1.0.0-rewrite Snapshots](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/getting-started/snapshots?utm_source=substack&utm_medium=blog&utm_campaign=dl4j_samediff_dsp)

Every week on [community.konduit.ai](https://community.konduit.ai/), we still see teams fighting two decade-old issues: `1.0.0-M2.1` builds hitting sudden slowdowns on modern NVIDIA GPUs (`CUDA 11.6` / RTX 30-series) and Maven builds failing with missing `org.nd4j` snapshot JARs.

The active **Eclipse Deeplearning4j `1.0.0-rewrite`** line fixes both at the root:
1. **Unified Maven coordinates:** All active `1.0.0-SNAPSHOT` modules now live under **`org.eclipse.deeplearning4j:*`** (`nd4j-api`, `nd4j-native`, `nd4j-cuda-12.9`, `samediff-llm`), replacing the legacy `org.nd4j:*` and `org.deeplearning4j:*` coordinates that stopped at `1.0.0-M2.1`.
2. **SameDiff + DynamicShapePlan (DSP):** Instead of reallocating workspaces and re-planning ops on every batch, DSP compiles shape-specialized execution plans and persists them on disk across JVM restarts (`DspPlanDiskCache`).
3. **Production-proven under real workloads:** The exact same multi-backend engine powers Kompile's local embeddings, OCR, and open-weight LLM runtime (`local-runtime`) across CPU, CUDA 12, Vulkan, Apple Silicon, and Android/iOS AOT SDX.

### Worked Example #2: Migrating a Legacy `org.nd4j` POM to `org.eclipse.deeplearning4j:1.0.0-SNAPSHOT`

```xml
<repositories>
  <repository>
    <id>central-portal-snapshots</id>
    <url>https://central.sonatype.com/repository/maven-snapshots/</url>
    <snapshots><enabled>true</enabled></snapshots>
    <releases><enabled>false</enabled></releases>
  </repository>
</repositories>

<dependencies>
  <dependency>
    <groupId>org.eclipse.deeplearning4j</groupId>
    <artifactId>nd4j-api</artifactId>
    <version>1.0.0-SNAPSHOT</version>
  </dependency>
  <!-- Choose your backend: nd4j-native (CPU) or nd4j-cuda-12.9 (NVIDIA CUDA 12.9) -->
  <dependency>
    <groupId>org.eclipse.deeplearning4j</groupId>
    <artifactId>nd4j-native</artifactId>
    <version>1.0.0-SNAPSHOT</version>
  </dependency>
</dependencies>
```

Need help migrating a production DL4J / SameDiff pipeline, tuning GPU memory pools, or bringing up custom models on CUDA, Vulkan, or mobile SDX? Talk directly with the maintainers at [Konduit DL4J & Runtime Consulting](https://www.konduit.ai/dl4j-consulting?utm_source=substack&utm_medium=blog&utm_campaign=dl4j_samediff_dsp).

---

## Draft #3 (Elthoria Organic Capture — Foundry VTT ACP v1 Bridge)

**Title:** Bringing a Local AI Game Master Into Foundry VTT Without Spoiling Your Players (ACP v1 Bridge Walkthrough)
**Suggested Substack Slug:** `local-ai-game-master-foundry-vtt-acp-bridge`
**Primary CTAs:** [Elthoria Foundry VTT Guide](https://elthoria.getkompile.com/gm/vtt?utm_source=substack&utm_medium=blog&utm_campaign=elthoria_foundry_vtt) · [World Setup Walkthrough](https://elthoria.getkompile.com/walkthroughs/world-setup-with-an-agent?utm_source=substack&utm_medium=blog&utm_campaign=elthoria_foundry_vtt)

Running a tabletop campaign in Foundry VTT alongside an AI assistant usually breaks in one of two ways: you constantly alt-tab to a browser chat that cannot see your active scene or tokens, or a cloud bot accidentally leaks GM secrets into public player chat.

**Elthoria** — an open-source tabletop agentic game environment powered by Kompile — ships an installable Foundry VTT v12/v13 module (`elthoria-acp-bridge`) that connects Foundry directly to your local machine over **Agent Client Protocol (ACP) v1** WebSockets:

- **100% local and GM-only:** `elthoria acp --ws --port 9188` binds strictly to `127.0.0.1` with a one-time auth token and allowed `Origin` check. Players never see your token or your prompts.
- **Private GM whispers with explicit Reveal:** Commands like `/elthoria`, `/elthoria-turn`, `/elthoria-ooc`, and `/elthoria-recap` stream into a private GM whisper with **Cancel** and **Reveal to Players** controls.
- **Scene-aware, spoiler-safe worlds:** Optionally attach your active Foundry scene grid and token positions privately while keeping factions, secrets, and non-omniscient NPC knowledge stored locally in your campaign folder.

Install the module in one click via the canonical manifest (`https://elthoria.getkompile.com/foundry/module.json`) and follow the full walkthrough at [Connecting Foundry VTT & Other VTTs](https://elthoria.getkompile.com/gm/vtt?utm_source=substack&utm_medium=blog&utm_campaign=elthoria_foundry_vtt).
