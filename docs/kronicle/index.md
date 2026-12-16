---
layout: home
title: Kronicle | Your Local Personal Brain & Knowledge Recorder
titleTemplate: false
description: Capture notes, voice memos, meetings, web clips, books, and existing vaults into one private, connected personal brain on your own computer — with flexible local models and zero mandatory schemas.
head:
  - - meta
    - property: og:image
      content: https://getkompile.github.io/kompile/images/logo/kronicle-logo.jpg

hero:
  name: Kronicle
  text: Write It Down, Speak It Out, Never Lose What You Know
  tagline: A local-first recording and personal knowledge utility that turns voice memos, rough notes, clippings, documents, and your existing apps into a searchable, connected personal brain — without forcing you into rigid folders or complex schemas.
  image:
    src: /images/logo/kronicle-logo.jpg
    alt: Kronicle Logo
  actions:
    - theme: brand
      text: How Kronicle Works
      link: '#how-kronicle-works'
    - theme: alt
      text: Try the Workflow Today
      link: '#try-kronicle'
    - theme: alt
      text: For Developers & Design Spec
      link: /kronicle/developers

features:
  - title: Capture Anything in Seconds
    details: Jot a quick thought, dictate a voice memo, drop in a meeting recording, clip an article, or snap a photo of a whiteboard or book page. Everything lands cleanly in one private timeline.
    link: '#how-kronicle-works'
    linkText: See the capture loop
  - title: Light Structure, Zero Ontology Tax
    details: No categories or schemas required up front. Kronicle connects people, projects, places, and ideas automatically through plain links, soft tags, and timelines — staying far lighter than enterprise catalog tools.
    link: '#plain-english-concepts'
    linkText: How the personal graph works
  - title: Flexible Local Models Built In
    details: Whisper for speech and voice recordings, both compact English and full multilingual BGE search models, swappable vision/OCR for scans and screenshots, and your choice of cloud or offline local AI.
    link: /kronicle/developers#flexible-model-presets
    linkText: Flexible model presets
  - title: Connects to Where Your Knowledge Already Lives
    details: Sync Obsidian vaults (preserving wikilinks and frontmatter), Notion pages, Google Drive, Gmail, Docs, Calendar, Email (IMAP), Slack, Discord, and local Markdown folders — all read-first and under your control.
    link: /concepts/integrations
    linkText: Supported integrations
  - title: Dedicated Personal-Brain Tools
    details: Capture notes, transcribe audio, tidy raw inbox dumps, trace what you thought about a topic over time, surface forgotten follow-ups, and ask questions with exact note and timestamp citations.
    link: /kronicle/developers#personal-brain-mcp-tools
    linkText: Personal-brain toolset
  - title: Private, Portable & Open Source
    details: Everything stays on hardware you own in plain Markdown and one portable brain file you can back up, move between machines, or connect to your favorite AI assistants. Apache-2.0 open source.
    link: /concepts/portable-knowledge-bases
    linkText: Portable knowledge files
---

<div class="vp-doc" style="max-width: 820px; margin: 24px auto 48px;">

<p style="text-align: center; font-size: 0.92rem; opacity: 0.85; margin: 0 0 36px;">
  <strong>Part of the Kompile Ecosystem</strong> (Kompile · Krucible · Kronicle · Elthoria) · <strong>Apache-2.0 Open Source</strong> · <strong>Kompile Spin</strong> *(built on Kompile's existing knowledge, audio, graph &amp; integration stack)*
</p>

## Built for everything you learn, notice, and want to remember

Most personal knowledge gets scattered the moment it arrives:

- A great idea hits during a walk, so it ends up as an untranscribed voice memo you never listen to again.
- Meeting notes live in one app, book highlights in another, screenshots in your Downloads folder, and half-finished thoughts in email drafts or Slack DMs to yourself.
- Traditional note apps force a painful tradeoff: either dump everything into flat folders that turn into a graveyard, or spend more time maintaining tags, templates, and folder taxonomies than actually thinking.
- Ordinary AI chat forgets what you told it last month — and uploading your journal, personal research, and private notes to a cloud vendor means handing over your life's archive.

**Kronicle** is a calm, local-first utility for recording and collecting whatever you know. Write it down, speak it out, or sync it from the apps you already use — and let Kronicle quietly connect the dots on your own computer.

---

## Key ideas in plain English {#plain-english-concepts}

Before you open the workspace, here are the everyday ideas Kronicle builds around:

- **Entry:** Anything you capture — a quick note, a voice memo, a meeting transcript, a clipped web page, a journal reflection, or a photo of handwritten notes. Every entry keeps its date, source, and plain text.
- **Inbox & Daily Chronicle:** A zero-friction landing spot where raw thoughts and recordings go first, organized chronologically so you never have to decide "which folder does this belong in?" before writing something down.
- **Soft Links & Tags (instead of heavy categories):** Unlike **[Krucible](/krucible/)**, which builds strict multi-layer category trees and audit rules for messy business catalogs, Kronicle keeps structure deliberately light. It follows your `[[wikilinks]]`, `#tags`, and mentions of people, projects, and topics — letting patterns emerge naturally without asking you to design an ontology.
- **Personal Graph:** Behind your plain Markdown notes, Kronicle maintains a lightweight local graph of how your notes, voice memos, people, books, and projects relate to one another over time — stored on your own machine so you can back it up or sync it across devices.
- **Background Gardening:** Periodically (or when you ask), Kronicle tidies your inbox: proposing links between related notes, pointing out duplicates or evolving opinions ("last March you wrote X; this week you wrote Y"), and pulling out forgotten action items or open questions.
- **Cited Recall:** When you ask *"What did I learn about sourdough hydration?"* or *"What did Alex recommend during our Tuesday call?"*, Kronicle answers from **your** recorded knowledge with exact links to the note, audio timestamp, or clipped page.

---

## How Kronicle works in four steps {#how-kronicle-works}

```text
  1. Capture Without Friction    Quick notes · Voice memos (Whisper) · Clippings · Scans & photos
         │                       Existing vaults & feeds (Obsidian, Notion, Google, Email, Slack, Discord)
         ▼
  2. Transcribe & Connect        Speech → timestamped text · Scans/screenshots → searchable text
         │                       Light entity, topic, wikilink & timeline linking (no schema required)
         ▼
  3. Garden & Synthesize         Tidy raw inbox notes · Spot related ideas across months
         │                       Surface open threads, follow-ups, and weekly/project digests
         ▼
  4. Recall Anywhere             Ask your personal brain in chat, browser, Obsidian, or any connected AI
                                 Every answer links straight back to the original note or recording
```

---

## Everyday ways people use Kronicle

### 1. Voice-First Capture & Meeting Recalls
Record a quick thought on the go or drop in an audio/video recording from a lecture, interview, or call. Kronicle transcribes it locally with **Whisper**, preserves timestamps, and links the people and ideas mentioned to notes you already wrote weeks ago.

### 2. Building a Lifelong Personal Wiki Without Folder Fatigue
Dump book notes, recipes, troubleshooting fixes, research snippets, and journal entries into your daily chronicle. Kronicle turns them into clean Markdown notes with gentle link suggestions — so your second brain stays useful even when you never have time to "organize."

### 3. Unifying Your Scattered Notes & Inboxes
Already have an Obsidian vault, Notion workspace, Gmail archive, Google Drive folders, saved Slack/Discord threads, or plain Markdown files? Connect them read-first through Kronicle's built-in integrations so one local search and graph spans everything you have collected.

### 4. Tracking How Your Thinking Evolves Over Time
Ask for a timeline on any topic, project, or person — *"Show me everything I've noted about home solar over the past year, including open questions"* — and get a chronological digest grounded strictly in your own entries, complete with source citations.

---

## Flexible models & built-in integrations

Kronicle is designed as a **pre-packaged Kompile spin** so personal-brain workflows work out of the box while keeping model choices flexible:

- **Speech & Audio:** **Whisper** is pre-selected as the default standard for voice memos, dictation, meetings, and audio/video recordings.
- **Search & Semantic Recall:** Includes **both lightweight English and larger multilingual BGE** embedding options — start small and fast on a laptop for English notes, or switch to the larger multilingual model if you write across languages or long documents — paired with optional reranking for sharper recall.
- **Vision & OCR (Swappable):** Choose the right vision/OCR engine for screenshots, scanned PDFs, receipts, or handwritten notes — from a compact local document reader to a broader local vision model or your existing multimodal cloud AI — without locking into one model.
- **Writing, Summarizing & Chat:** Bring your existing ChatGPT, Claude, Gemini, Copilot, or OpenRouter account, or run an offline local model so deeply personal journals never leave your machine.
- **Integrations Ready Out of the Box:** Obsidian vaults (with two-way NoteSync and file watching), Notion, Google (Drive, Gmail, Docs, Calendar), Email (IMAP), Slack, Discord, web clips, and local Markdown folders — with logins stored locally on your machine.

---

## Try the Kronicle workflow today {#try-kronicle}

> [!NOTE]
> **Spin Packaging Status:** Kronicle is currently being refined from Kompile's existing knowledge, audio transcription, memory gardening, graph, and integration capabilities. The standalone `kronicle` installer (`~/.kronicle`) will follow once the messaging, model presets, and dedicated personal-brain toolset are finalized.

You can already use every core piece of Kronicle inside **[Kompile](/getting-started/)** today:

```bash
# 1. Start Kompile's local workspace and connect your vaults & apps in /#/integrations
kompile chat --web

# 2. (Optional) Add local models for offline search, Whisper audio, and document OCR
kompile install local-runtime

# 3. Point at your Obsidian vault, Notion, Google, Email, or local notes folder
#    Inside chat:
/integrations
/integrations obsidian set personal path=/path/to/your/vault watch=true
```

From inside chat or the browser workspace, you can dictate or transcribe audio, crawl notes and PDFs into your local graph, garden your memory, and query everything with exact citations.

---

## Four focused tools on one shared open-source foundation

| Product | Built For | Graph & Type Weight | Where to Go |
|---|---|---|---|
| **[Kompile](/)** | **Software developers** running coding agents (Claude Code, Codex, OpenCode, and local models) across repositories and machines. | Code index, LSP & project memory | [Kompile Home](/) |
| **[Krucible](/krucible/)** | **Analysts & ops teams** organizing messy product catalogs, parts/SKUs, spreadsheets, PDFs, and ERP exports into cited decisions. | Heavy: category trees, fuzzy types, SKU reconciliation & strict audits | [Krucible Overview](/krucible/) |
| **Kronicle** *(this page)* | **Individuals, writers & researchers** recording thoughts, voice memos, notes, clippings, and synced vaults into a private personal brain. | **Light:** emergent wikilinks, soft tags, timelines & background gardening | [Kronicle Design & Developers](/kronicle/developers) |
| **Elthoria** | **Interactive worlds and tabletop games** built on the same isolated local-first foundation. | Authoritative game state & world lore | [Elthoria Docs ↗](https://elthoria-ai.github.io/elthoria-harness/) |

---

## Common questions

**How is Kronicle different from Krucible?**
Both are built on Kompile's local knowledge graph, but they serve different jobs. **Krucible** is built for messy operational data (large SKU catalogs, supplier spreadsheets, invoices, and ERP exports) where strict category trees, conflict sign-off, and formal audit verdicts matter. **Kronicle** is intentionally lighter: no mandatory ontologies or ERP connectors — just fast capture (text, voice, clips, scans), personal integrations (Obsidian, Notion, Google, Email, Slack/Discord), soft links, timelines, and gentle background gardening.

**How is Kronicle different from Obsidian or Notion?**
Kronicle does not ask you to abandon Obsidian or Notion — it plugs right into them. It adds local Whisper voice/meeting transcription, flexible local semantic search, cross-app linking across email/chat/clips/files, background note gardening, and a local personal-brain assistant that can work completely offline or connect to any AI tool you already use.

**Do I have to organize everything into folders or schemas first?**
No. Write or speak into your daily chronicle, drop files in, or connect an existing vault. Kronicle links related notes automatically and surfaces gentle suggestions when you want to clean things up.

**Does my personal journal or voice archive get uploaded to the cloud?**
Not unless you choose a cloud AI provider for chat. Your notes, transcripts, search index, personal graph, and integration logins stay locally on your own computer — and you can run fully offline with local models whenever you want.

---

## For Developers, Contributors & Spin Spec

Review the full architecture, flexible model presets, integration matrix, and proposed dedicated personal-brain MCP toolset (ideal for refining Kronicle's design before standalone packaging):

- **[Kronicle for Developers & Integrators →](/kronicle/developers)** — spin profile, flexible model slots, integration defaults, personal-brain MCP tools, and how Kronicle compares to Krucible and other PKM tools
- **[Integrations Overview →](/concepts/integrations)** — Obsidian vaults, NoteSync, Notion, Google, Microsoft, Email, Slack, and Discord
- **[Persistent Memory & Gardening →](/concepts/memory)** — Markdown memory, semantic recall, and background gardening
- **[Building a Kompile Spin →](/cli/spins)** — how curated Kompile spins are packaged and isolated

</div>
