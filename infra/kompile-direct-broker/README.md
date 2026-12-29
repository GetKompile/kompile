# Kompile Direct DNS-01 Broker (`direct-dns.getkompile.com`)

Stateless Cloudflare Worker that gives every Kompile installation zero-config, browser-trusted Let's Encrypt HTTPS for private LAN (`10/8`, `172.16/12`, `192.168/16`) and Tailscale (`100.64/10`) IPv4 addresses — without end users buying a domain, configuring Cloudflare, using Tailscale, or installing a local Root CA.

## Security Model

- **Private TLS keys never leave the user's machine**: Each Kompile node generates its own RSA-2048 TLS keypair locally and runs RFC 8555 ACME v2 directly against Let's Encrypt.
- **Zero-trust Ed25519 node ownership**: Each node generates a persistent Ed25519 keypair (`~/.kompile/certs/kompile-direct-node.key`). Its `<node-id>` is the first 16 lowercase base32 characters of `SHA-256(raw32ByteEd25519PublicKey)`. Every broker call is signed with Ed25519 (`X-Kompile-Node-Id`, `X-Kompile-PubKey`, `X-Kompile-Timestamp`, `X-Kompile-Signature`) with a ±300s clock skew window.
- **Strict namespace isolation**: A node can only touch `_acme-challenge.<node-id>.direct.getkompile.com` (TXT) and `<a-b-c-d>.<node-id>.direct.getkompile.com` (A, RFC1918 + 100.64/10 only). Public IPs and arbitrary DNS names are rejected.

## Deploy

```bash
cd infra/kompile-direct-broker
npm install
CLOUDFLARE_API_TOKEN=$(cat ~/.kompile/certs/cloudflare-workers.token) \
  npx wrangler secret put CF_DNS_TOKEN < ~/.kompile/certs/cloudflare-dns.token
CLOUDFLARE_API_TOKEN=$(cat ~/.kompile/certs/cloudflare-workers.token) \
  npx wrangler deploy
```

Verify live:

```bash
curl -fsS https://direct-dns.getkompile.com/v1/health
```
