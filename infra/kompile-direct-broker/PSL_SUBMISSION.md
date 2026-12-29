# Scaling `direct.getkompile.com`: Let's Encrypt Rate-Limit Override & Public Suffix List (PSL)

## 1. Immediate Public Launch: Let's Encrypt Rate-Limit Override (No User Minimum)

Let's Encrypt defaults to **50 certificates per registered domain per week**.
PSL explicitly prohibits submitting a domain solely to bypass Let's Encrypt limits — instead, Let's Encrypt provides an official **Rate Limit Override** process for self-hosted/LAN tools like Kompile Direct:

- Form: https://letsencrypt.org/docs/rate-limits/#overrides
- Domain: `direct.getkompile.com` (and `getkompile.com`)
- Rationale: Kompile Direct issues one wildcard cert (`*.<node-id>.direct.getkompile.com`) per self-hosted user machine via RFC 8555 ACME DNS-01 (RFC 1918 + `100.64/10` IPs only).

## 2. Public Suffix List (`publicsuffix/list`) Prerequisites

Per the official `publicsuffix/list` PR template (`.github/pull_request_template.md`), a PR for `direct.getkompile.com` will only be accepted once **all 5** requirements are met:

1. **Domain registration term >= 2 years remaining**:
   - `getkompile.com` currently expires **Aug 26, 2027** (renew at Hover for +2 years so expiry is > Dec 2028 before opening the PR).
2. **Minimum active scale (2,000–3,000 distinct subdomain users)**:
   - PSL requires at least 2,000–3,000 distinct users actively operating subdomains under `direct.getkompile.com`.
3. **Abuse & Security endpoints (ALREADY LIVE on the Worker)**:
   - Abuse page: `https://direct.getkompile.com/` and `https://direct.getkompile.com/abuse` (no login required)
   - RFC 9116 security metadata: `https://direct.getkompile.com/.well-known/security.txt`
4. **Role-based mailboxes actively monitored (<30d response)**:
   - Ensure `abuse@getkompile.com`, `security@getkompile.com`, and `abuse@direct.getkompile.com` / `security@direct.getkompile.com` (or MX + routing via Cloudflare Email Routing) deliver to a monitored inbox.
5. **DNS verification TXT record (once PR is opened)**:
   - `_psl.direct.getkompile.com  TXT  "https://github.com/publicsuffix/list/pull/<PR_NUMBER>"`

## 3. Exact PSL Entry (Once Prerequisites Above Are Met)

In `public_suffix_list.dat` under `===BEGIN PRIVATE DOMAINS===` (alphabetical by org name):

```text
// Kompile Inc. : https://getkompile.com
// Submitted by Kompile Security <security@getkompile.com>
direct.getkompile.com
```
