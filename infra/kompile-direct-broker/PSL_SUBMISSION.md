# Public Suffix List (PSL) Submission for `direct.getkompile.com`

Adding `direct.getkompile.com` to the Mozilla / Public Suffix List (`publicsuffix/list`) accomplishes two things for public Kompile users:

1. **Browser cookie & origin isolation**: Browsers treat `<node-id>.direct.getkompile.com` as an independent site (`eTLD+1`) isolated from `getkompile.com` and from every other user's `<other-node>.direct.getkompile.com`.
2. **Let's Encrypt rate-limit isolation**: Each user's `*.<node-id>.direct.getkompile.com` gets its own independent Let's Encrypt 50-certs/week quota instead of sharing one quota across all `getkompile.com` users.

## Exact PSL Entry (Private Domains section of `public_suffix_list.dat`)

```text
// Kompile Inc. : https://getkompile.com
// Submitted by Adam Gibson <adam@getkompile.com>
direct.getkompile.com
*.direct.getkompile.com
```

*(Note: verify whether `direct.getkompile.com` alone vs `*.direct.getkompile.com` best matches the node naming scheme `<ip>.<node-id>.direct.getkompile.com` — since `<node-id>` is the per-user isolation boundary, `direct.getkompile.com` makes `<node-id>.direct.getkompile.com` the registrable domain so every `<ip>.<node-id>.direct.getkompile.com` shares one site per node and is strictly isolated from every other node AND from `getkompile.com`! Use `direct.getkompile.com` only, NOT `*.direct.getkompile.com`.)*

## Required DNS Ownership Verification Record

PSL requires a `_psl` TXT record pointing to the Pull Request URL on `https://github.com/publicsuffix/list`:

```text
_psl.direct.getkompile.com  TXT  "https://github.com/publicsuffix/list/pull/<PR_NUMBER>"
```

## Steps to Submit

1. Fork `https://github.com/publicsuffix/list` under `GetKompile` (or `agibsonccc`).
2. Add the 3-line block above (sorted alphabetically in the `===BEGIN PRIVATE DOMAINS===` section of `public_suffix_list.dat` — using `direct.getkompile.com`).
3. Open a PR on `publicsuffix/list` explaining:
   - Kompile issues per-node subdomains `<ip-dashed>.<node-id>.direct.getkompile.com` to independent self-hosted LAN users (same architecture as `plex.direct` and `myfritz.net`).
   - Each `<node-id>` is cryptographically bound to an independent user's local machine and must not share cookies or HSTS state with `getkompile.com` or other users' nodes.
4. Once the PR number is created, publish `_psl.direct.getkompile.com` TXT = `"https://github.com/publicsuffix/list/pull/<PR_NUMBER>"` in Cloudflare DNS so the PSL bot verifies ownership automatically.
5. In parallel (for immediate high-volume launches before PSL propagates to Let's Encrypt), submit a Let's Encrypt Rate Limit Override request at https://letsencrypt.org/docs/rate-limits/#overrides for `direct.getkompile.com`.
