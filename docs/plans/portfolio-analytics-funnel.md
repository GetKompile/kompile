# Konduit & Kompile Cross-Portfolio Analytics & Funnel Runbook

Unified cross-website funnel analytics across all Konduit and Kompile properties using **one PostHog project**, custom `*.getkompile.com` subdomains hosted on **GitHub Pages**, first-party reverse proxies (`/ph-k`) on Vercel, server-side conversion capture, and **read-only PostHog MCP** access for AI agents.

---

## 1. Portfolio Domain & `site` Property Map

Every property sends events into the **same PostHog project**, tagged with `site` and `portfolio`:

| Domain | Hosting | Repo | `site` | `portfolio` | Cookie Sharing |
|---|---|---|---|---|---|
| `https://getkompile.com/` | Vercel (Next.js 14) | `../kompile-website` | `kompile_web` | `kompile` | `*.getkompile.com` |
| `https://docs.getkompile.com/` | GitHub Pages (VitePress) | `kompile/docs` | `kompile_docs` | `kompile` | `*.getkompile.com` |
| `https://krucible.getkompile.com/` | GitHub Pages (VitePress) | `../krucible-harness/docs` | `krucible_docs` | `kompile` | `*.getkompile.com` |
| `https://elthoria.getkompile.com/` | GitHub Pages (VitePress) | `../elthoria-harness/docs` | `elthoria_docs` | `kompile` | `*.getkompile.com` |
| `https://library.getkompile.com/` | GitHub Pages (VitePress) | `kompile/docs-library` | `kompile_library_docs` | `kompile` | `*.getkompile.com` |
| `https://konduit.ai/` | Vercel (Next.js 12) | `../konduit-nextjs-tailwindcss` | `konduit_web` | `konduit` | `*.konduit.ai` |
| `https://community.konduit.ai/` | Discourse | Hosted Discourse | `dl4j_community` | `konduit` | `*.konduit.ai` |
| `https://deeplearning4j.konduit.ai/` | GitBook | `../deeplearning4j-docs` | `dl4j_docs` (filter by `$host = 'deeplearning4j.konduit.ai'`) | `konduit` | `*.konduit.ai` |

Cross-apex journeys (`*.konduit.ai` ↔ `*.getkompile.com`) automatically propagate `distinct_id` and `session_id` via `#ph_id=...&ph_sid=...`, which the receiving site reads into `posthog.init(..., { bootstrap })` and immediately strips via `history.replaceState`.

---

## 2. One-Time External Setup Checklist

### A. DNS Records (Keep GitHub Pages Hosting)
Add these `CNAME` records in your `getkompile.com` DNS provider:

| Type | Host / Name | Target | GitHub Repo → Settings → Pages Custom Domain |
|---|---|---|---|
| `CNAME` | `docs` | `getkompile.github.io` | `GetKompile/kompile` → `docs.getkompile.com` (Enforce HTTPS) |
| `CNAME` | `krucible` | `getkompile.github.io` | `GetKompile/Krucible` → `krucible.getkompile.com` (Enforce HTTPS) |
| `CNAME` | `elthoria` | `elthoria-ai.github.io` | `elthoria-ai/elthoria-harness` → `elthoria.getkompile.com` (Enforce HTTPS) |
| `CNAME` | `library` | `getkompile.github.io` | *(when `docs-library` Pages workflow is enabled)* → `library.getkompile.com` |

> GitHub Pages automatically 301-redirects `getkompile.github.io/kompile/*` → `docs.getkompile.com/*`, `getkompile.github.io/Krucible/*` → `krucible.getkompile.com/*`, and `elthoria-ai.github.io/elthoria-harness/*` → `elthoria.getkompile.com/*`.

### B. PostHog Project Configuration (US Cloud — Pre-Wired)
- **Project Token**: `phc_kYQfMGiQZfTCdEWA3LCcdjmxho9Z7JfErsSmYZ4KUAYc` (verified **US Cloud**, `https://us.i.posthog.com`)
- **GitHub Actions Variables** (already set via `gh variable set` on `GetKompile/kompile`, `GetKompile/Krucible`, and `elthoria-ai/elthoria-harness`):
  - `VITE_POSTHOG_KEY` = `phc_kYQfMGiQZfTCdEWA3LCcdjmxho9Z7JfErsSmYZ4KUAYc`
  - `VITE_POSTHOG_REGION` = `us`
- **Vercel (`kompile-website` & `konduit-nextjs-tailwindcss`)**: Pre-wired with the public `phc_` token as default fallback (skipping `localhost` automatically). Optionally override via `NEXT_PUBLIC_POSTHOG_KEY`, `NEXT_PUBLIC_POSTHOG_REGION`, or `NEXT_PUBLIC_POSTHOG_HOST` in Vercel project settings.

### C. GitBook (`deeplearning4j.konduit.ai`)
1. Open GitBook Organization or Space Settings → **Integrations** → **PostHog**.
2. Enter Project API Key `phc_kYQfMGiQZfTCdEWA3LCcdjmxho9Z7JfErsSmYZ4KUAYc` and instance host **`https://www.getkompile.com/ph-k`** (or `https://www.konduit.ai/ph-k` once `konduit-nextjs-tailwindcss` is deployed). Avoid direct `https://us.i.posthog.com` where supported—ad blockers drop direct PostHog traffic on GitBook while first-party `/ph-k` preserves full funnel attribution.
3. Enable for the published Deeplearning4j docs space. (Because GitBook serves on `deeplearning4j.konduit.ai`, cookies share automatically with `konduit.ai` and `community.konduit.ai`.)

### D. Discourse (`community.konduit.ai`)
Go to **Admin → Customize → Themes → active theme → Edit CSS/HTML → `</head>`** and paste:

```html
<script>
(function () {
  var API_KEY = 'phc_kYQfMGiQZfTCdEWA3LCcdjmxho9Z7JfErsSmYZ4KUAYc';
  var API_HOST = 'https://www.getkompile.com/ph-k';
  var UI_HOST = 'https://us.posthog.com';
  var CROSS_APEX = {
    'getkompile.com': 1, 'www.getkompile.com': 1,
    'docs.getkompile.com': 1, 'krucible.getkompile.com': 1,
    'elthoria.getkompile.com': 1, 'library.getkompile.com': 1
  };

  function readBootstrap() {
    var h = window.location.hash || '';
    if (h.indexOf('ph_id=') === -1) return null;
    var parts = h.replace(/^#/, '').split('&'), kept = [], d = '', s = '';
    for (var i = 0; i < parts.length; i++) {
      if (parts[i].indexOf('ph_id=') === 0) d = decodeURIComponent(parts[i].slice(6));
      else if (parts[i].indexOf('ph_sid=') === 0) s = decodeURIComponent(parts[i].slice(7));
      else if (parts[i]) kept.push(parts[i]);
    }
    try {
      window.history.replaceState(
        window.history.state, '',
        window.location.pathname + window.location.search + (kept.length ? '#' + kept.join('&') : '')
      );
    } catch (e) {}
    return d ? (s ? { distinctID: d, sessionID: s } : { distinctID: d }) : null;
  }

  !function(t,e){var o,n,p,r;e.__SV||(window.posthog=e,e._i=[],e.init=function(i,s,a){function g(t,e){var o=e.split(".");2==o.length&&(t=t[o[0]],e=o[1]),t[e]=function(){t.push([e].concat(Array.prototype.slice.call(arguments,0)))}}(p=t.createElement("script")).type="text/javascript",p.crossOrigin="anonymous",p.async=!0,p.src=s.api_host.replace(/\/+$/,"")+"/static/array.js",(r=t.getElementsByTagName("script")[0]).parentNode.insertBefore(p,r);var u=e;for(void 0!==a?u=e[a]=[]:a="posthog",u.people=u.people||[],u.toString=function(t){var e="posthog";return"posthog"!==a&&(e+="."+a),t||(e+=" (stub)"),e},u.people.toString=function(){return u.toString(1)+".people (stub)"},o="init capture register register_once unregister identify alias get_distinct_id get_session_id".split(" "),n=0;n<o.length;n++)g(u,o[n]);e._i.push([i,s,a])},e.__SV=1)}(document,window.posthog||[]);

  var boot = readBootstrap();
  var cfg = {
    api_host: API_HOST,
    ui_host: UI_HOST,
    cross_subdomain_cookie: true,
    person_profiles: 'identified_only',
    capture_pageview: true,
    capture_pageleave: true
  };
  if (boot) cfg.bootstrap = boot;
  window.posthog.init(API_KEY, cfg);
  window.posthog.register({ site: 'dl4j_community', portfolio: 'konduit' });

  document.addEventListener('click', function (ev) {
    var a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
    if (!a) return;
    try {
      var u = new URL(a.href, window.location.href);
      if (CROSS_APEX[u.hostname] && u.hash.indexOf('ph_id=') === -1 && window.posthog.get_distinct_id) {
        var did = window.posthog.get_distinct_id();
        var sid = window.posthog.get_session_id ? window.posthog.get_session_id() : '';
        if (did) {
          var add = 'ph_id=' + encodeURIComponent(did) + (sid ? '&ph_sid=' + encodeURIComponent(sid) : '');
          var cur = u.hash.replace(/^#/, '');
          u.hash = cur ? cur + '&' + add : add;
          a.href = u.toString();
        }
      }
      if (CROSS_APEX[u.hostname] || u.hostname === 'konduit.ai' || u.hostname === 'deeplearning4j.konduit.ai' || u.hostname === 'github.com') {
        window.posthog.capture('cta_clicked', {
          site: 'dl4j_community',
          target_url: u.origin + u.pathname,
          target_host: u.hostname,
          link_text: (a.textContent || '').trim().slice(0, 120),
          source_path: window.location.pathname
        }, { transport: 'sendBeacon', send_instantly: true });
      }
    } catch (e) {}
  }, true);
})();
</script>
```

---

## 3. Event Taxonomy (Standardized for Funnel Queries)

| Event | Where Emitted | Key Properties |
|---|---|---|
| `$pageview` | All sites (SPA-aware on Next.js & VitePress) | `site`, `$host`, `$pathname`, `$referrer`, `utm_source`, `utm_medium`, `utm_campaign` |
| `cta_clicked` | All sites (via `sendBeacon` on outbound portfolio/GitHub clicks) | `site`, `target_url`, `target_host`, `link_text`, `source_path` |
| `install_cmd_copied` | `getkompile.com` (`/`, `/coding`, `/krucible`), `docs.getkompile.com`, `krucible.getkompile.com`, `elthoria.getkompile.com` | `site`, `product`, `platform`, `channel`, `surface` |
| `lead_submitted` | **Server-side** in `kompile-website` and `konduit-nextjs-tailwindcss` `/api/sendgrid.js` (plus `$identify`) | `site`, `portfolio`, `form_type` (`kompile_enterprise_demo` \| `konduit_enquiry` \| `dl4j_consulting`), `source_page`, `landing_page`, `referrer`, `utm_*`, `company` |
| `lead_form_confirmed` | Client backup on HTTP 200 from `/api/sendgrid` | `site`, `form_type`, `source_page` |

---

## 4. Connecting Agents (Read-Only PostHog MCP)

PostHog provides an official hosted MCP server with a built-in read-only mode (`?readonly=true` + optional `x-posthog-read-only: true` header).

### Claude Code / Codex / Kompile `.mcp.json` snippet
Add this to `~/.claude.json` or project `.mcp.json` (recommended: use a Personal API Key scoped to read-only analytics/insights/query):

```json
{
  "mcpServers": {
    "posthog": {
      "type": "http",
      "url": "https://mcp.posthog.com/mcp?readonly=true&features=insights,dashboards,web-analytics,query",
      "headers": {
        "Authorization": "Bearer ${POSTHOG_PERSONAL_API_KEY}",
        "x-posthog-read-only": "true"
      }
    }
  }
}
```

Or install interactively via OAuth:
```bash
claude mcp add --transport http posthog "https://mcp.posthog.com/mcp?readonly=true"
```

---

## 5. Starter HogQL Queries for Agents

Agents connected to PostHog MCP (`execute-sql` / `insights`) can run these immediately:

### A. Traffic & Engagement by Portfolio Surface (Last 30 Days)
```sql
SELECT
  coalesce(nullIf(properties.site, ''), properties.$host) AS surface,
  count() AS pageviews,
  count(DISTINCT person_id) AS unique_visitors
FROM events
WHERE event = '$pageview'
  AND timestamp >= now() - INTERVAL 30 DAY
GROUP BY surface
ORDER BY unique_visitors DESC
```

### B. Cross-Portfolio Funnel: DL4J / Konduit → Kompile → Install or Lead
> **HogQL Note:** Always include both apex and `www.` hosts (Vercel 308-redirects apex → `www.*`), and wrap `timestamp` in `toNullable(timestamp)` inside `minIf(...)` — ClickHouse's `minIf` on a non-nullable `DateTime` returns `1970-01-01 00:00:00` instead of `NULL` when no rows match, which would make `IS NOT NULL` always true.

```sql
WITH journeys AS (
  SELECT
    person_id,
    minIf(
      toNullable(timestamp),
      toString(properties.$host) IN ('deeplearning4j.konduit.ai', 'community.konduit.ai', 'konduit.ai', 'www.konduit.ai')
        OR toString(properties.portfolio) = 'konduit'
    ) AS t_konduit,
    minIf(
      toNullable(timestamp),
      toString(properties.$host) IN ('getkompile.com', 'www.getkompile.com', 'docs.getkompile.com', 'krucible.getkompile.com', 'elthoria.getkompile.com', 'library.getkompile.com')
        OR toString(properties.portfolio) = 'kompile'
    ) AS t_kompile,
    minIf(toNullable(timestamp), event = 'install_cmd_copied') AS t_install,
    minIf(toNullable(timestamp), event = 'lead_submitted') AS t_lead
  FROM events
  WHERE timestamp >= now() - INTERVAL 30 DAY
  GROUP BY person_id
)
SELECT
  countIf(t_konduit IS NOT NULL) AS step1_konduit_or_dl4j,
  countIf(t_konduit IS NOT NULL AND t_kompile IS NOT NULL AND t_kompile >= t_konduit) AS step2_reached_kompile,
  countIf(t_kompile IS NOT NULL AND t_install IS NOT NULL AND t_install >= t_kompile) AS step3_copied_install,
  countIf(t_lead IS NOT NULL) AS total_leads_submitted
FROM journeys
```

### C. Top Converting Landing Pages & Verticals (`getkompile.com` + `konduit.ai`)
```sql
SELECT
  properties.site AS site,
  properties.form_type AS form_type,
  properties.landing_page AS landing_page,
  properties.source_page AS conversion_page,
  properties.utm_source AS utm_source,
  count() AS leads
FROM events
WHERE event = 'lead_submitted'
  AND timestamp >= now() - INTERVAL 90 DAY
GROUP BY site, form_type, landing_page, conversion_page, utm_source
ORDER BY leads DESC
```

### D. Install Copy Conversion Rate by Kompile Surface
```sql
SELECT
  properties.site AS site,
  properties.product AS product,
  properties.surface AS surface,
  count() AS copy_events,
  count(DISTINCT person_id) AS unique_copiers
FROM events
WHERE event = 'install_cmd_copied'
  AND timestamp >= now() - INTERVAL 30 DAY
GROUP BY site, product, surface
ORDER BY unique_copiers DESC
```

### E. Bot-Filtered Human KPI View for Discourse (`community.konduit.ai`)
Discourse attracts headless scrapers hitting `/u/*/profile-hidden` and `/badges/*` with missing `$browser`/`$os`. Use this query to isolate human topic readers:
```sql
SELECT
  toDate(timestamp) AS day,
  count() AS human_topic_pvs,
  uniqExact(person_id) AS human_topic_uvs
FROM events
WHERE event = '$pageview'
  AND toString(properties.$host) = 'community.konduit.ai'
  AND properties.$browser IS NOT NULL
  AND properties.$os IS NOT NULL
  AND toString(properties.$pathname) NOT LIKE '/u/%/profile-hidden%'
  AND toString(properties.$pathname) NOT LIKE '/badges/%'
  AND timestamp >= now() - INTERVAL 30 DAY
GROUP BY day
ORDER BY day DESC
```
