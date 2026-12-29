/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

export interface Env {
  BASE_DOMAIN: string;
  CF_ZONE_ID: string;
  CF_DNS_TOKEN: string;
  MAX_IPS_PER_NODE?: string;
  MAX_TIMESTAMP_SKEW_SECONDS?: string;
}

const CF_API_BASE = "https://api.cloudflare.com/client/v4";
const BASE32_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";
const NODE_ID_RE = /^[a-z2-7]{16}$/;
const TXT_VALUE_RE = /^[A-Za-z0-9_-]{32,128}$/;

interface CloudflareDnsRecord {
  id: string;
  type: string;
  name: string;
  content: string;
  ttl: number;
  proxied: boolean;
}

interface CloudflareResponse<T> {
  success: boolean;
  errors?: Array<{ code: number; message: string }>;
  result?: T;
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
    },
  });
}

function base64UrlDecode(input: string): Uint8Array {
  const padded = input.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (input.length % 4)) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function encodeBase32Lower(bytes: Uint8Array, maxChars: number): string {
  let bits = 0;
  let value = 0;
  let out = "";
  for (let i = 0; i < bytes.length && out.length < maxChars; i++) {
    value = (value << 8) | bytes[i];
    bits += 8;
    while (bits >= 5 && out.length < maxChars) {
      out += BASE32_ALPHABET[(value >>> (bits - 5)) & 31];
      bits -= 5;
    }
  }
  if (bits > 0 && out.length < maxChars) {
    out += BASE32_ALPHABET[(value << (5 - bits)) & 31];
  }
  return out;
}

function hexEncode(bytes: Uint8Array): string {
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, "0");
  }
  return out;
}

async function sha256(data: Uint8Array): Promise<Uint8Array> {
  const digest = await crypto.subtle.digest("SHA-256", data);
  return new Uint8Array(digest);
}

async function deriveNodeId(rawEd25519PubKey: Uint8Array): Promise<string> {
  const digest = await sha256(rawEd25519PubKey);
  return encodeBase32Lower(digest, 16);
}

/**
 * Verifies Ed25519 proof-of-possession for the claimed nodeId.
 * Canonical string: "<METHOD>\n<PATH>\n<TIMESTAMP>\n<SHA256_HEX_BODY>"
 */
async function authenticateNode(
  request: Request,
  pathname: string,
  bodyBytes: Uint8Array,
  maxSkewSeconds: number
): Promise<{ ok: true; nodeId: string } | { ok: false; response: Response }> {
  const nodeId = (request.headers.get("X-Kompile-Node-Id") || "").trim().toLowerCase();
  const pubKeyB64 = (request.headers.get("X-Kompile-PubKey") || "").trim();
  const timestampRaw = (request.headers.get("X-Kompile-Timestamp") || "").trim();
  const sigB64 = (request.headers.get("X-Kompile-Signature") || "").trim();

  if (!NODE_ID_RE.test(nodeId) || !pubKeyB64 || !timestampRaw || !sigB64) {
    return {
      ok: false,
      response: jsonResponse({ error: "Missing or malformed Kompile Ed25519 auth headers" }, 401),
    };
  }

  const ts = Number.parseInt(timestampRaw, 10);
  if (!Number.isFinite(ts)) {
    return { ok: false, response: jsonResponse({ error: "Invalid timestamp" }, 401) };
  }
  const nowSec = Math.floor(Date.now() / 1000);
  if (Math.abs(nowSec - ts) > maxSkewSeconds) {
    return {
      ok: false,
      response: jsonResponse({ error: "Request timestamp outside allowed clock skew window" }, 401),
    };
  }

  let pubKeyBytes: Uint8Array;
  let sigBytes: Uint8Array;
  try {
    pubKeyBytes = base64UrlDecode(pubKeyB64);
    sigBytes = base64UrlDecode(sigB64);
  } catch {
    return { ok: false, response: jsonResponse({ error: "Invalid base64url auth header" }, 401) };
  }

  if (pubKeyBytes.length !== 32 || sigBytes.length !== 64) {
    return { ok: false, response: jsonResponse({ error: "Invalid Ed25519 key or signature length" }, 401) };
  }

  const expectedNodeId = await deriveNodeId(pubKeyBytes);
  if (expectedNodeId !== nodeId) {
    return { ok: false, response: jsonResponse({ error: "Node ID does not match public key" }, 403) };
  }

  const bodyHashHex = hexEncode(await sha256(bodyBytes));
  const canonical = `${request.method.toUpperCase()}\n${pathname}\n${timestampRaw}\n${bodyHashHex}`;
  const canonicalBytes = new TextEncoder().encode(canonical);

  let verified = false;
  try {
    const key = await crypto.subtle.importKey("raw", pubKeyBytes, { name: "Ed25519" }, false, ["verify"]);
    verified = await crypto.subtle.verify("Ed25519", key, sigBytes, canonicalBytes);
  } catch {
    verified = false;
  }

  if (!verified) {
    return { ok: false, response: jsonResponse({ error: "Invalid Ed25519 signature" }, 403) };
  }

  return { ok: true, nodeId };
}

/**
 * Only allows private RFC1918 LAN IPv4s (10/8, 172.16/12, 192.168/16) and Tailscale/CGNAT
 * (100.64/10) so the managed direct domain can never be pointed at public internet IPs.
 */
function isAllowedPrivateLanIpv4(ip: string): boolean {
  const parts = ip.split(".");
  if (parts.length !== 4) {
    return false;
  }
  const octets: number[] = [];
  for (const part of parts) {
    if (!/^(0|[1-9][0-9]{0,2})$/.test(part)) {
      return false;
    }
    const n = Number.parseInt(part, 10);
    if (n < 0 || n > 255) {
      return false;
    }
    octets.push(n);
  }
  const [a, b] = octets;
  if (a === 10) return true; // 10.0.0.0/8
  if (a === 172 && b >= 16 && b <= 31) return true; // 172.16.0.0/12
  if (a === 192 && b === 168) return true; // 192.168.0.0/16
  if (a === 100 && b >= 64 && b <= 127) return true; // 100.64.0.0/10 (Tailscale / CGNAT)
  return false;
}

async function cfApi<T>(env: Env, method: string, path: string, body?: unknown): Promise<T> {
  const resp = await fetch(`${CF_API_BASE}${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${env.CF_DNS_TOKEN}`,
      "Content-Type": "application/json",
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const data = (await resp.json()) as CloudflareResponse<T>;
  if (!resp.ok || !data.success) {
    const msg = data.errors?.map((e) => `${e.code}: ${e.message}`).join("; ") || `HTTP ${resp.status}`;
    throw new Error(`Cloudflare DNS API error: ${msg}`);
  }
  return data.result as T;
}

async function listDnsRecords(env: Env, type: string, name: string): Promise<CloudflareDnsRecord[]> {
  const q = new URLSearchParams({ type, name, per_page: "50" });
  return cfApi<CloudflareDnsRecord[]>(env, "GET", `/zones/${env.CF_ZONE_ID}/dns_records?${q.toString()}`);
}

async function handleChallengePresent(env: Env, nodeId: string, body: Record<string, unknown>): Promise<Response> {
  const txtValue = typeof body.txtValue === "string" ? body.txtValue.trim() : "";
  if (!TXT_VALUE_RE.test(txtValue)) {
    return jsonResponse({ error: "Invalid DNS-01 txtValue" }, 400);
  }

  const fqdn = `_acme-challenge.${nodeId}.${env.BASE_DOMAIN}`;
  const existing = await listDnsRecords(env, "TXT", fqdn);
  const quoted = `"${txtValue}"`;
  const match = existing.find((r) => r.content === txtValue || r.content === quoted);
  if (match) {
    return jsonResponse({ ok: true, fqdn, recordId: match.id, existing: true });
  }

  const created = await cfApi<CloudflareDnsRecord>(env, "POST", `/zones/${env.CF_ZONE_ID}/dns_records`, {
    type: "TXT",
    name: fqdn,
    content: quoted,
    ttl: 60,
    proxied: false,
  });
  return jsonResponse({ ok: true, fqdn, recordId: created.id, existing: false });
}

async function handleChallengeCleanup(env: Env, nodeId: string, body: Record<string, unknown>): Promise<Response> {
  const txtValue = typeof body.txtValue === "string" ? body.txtValue.trim() : "";
  if (txtValue && !TXT_VALUE_RE.test(txtValue)) {
    return jsonResponse({ error: "Invalid DNS-01 txtValue" }, 400);
  }

  const fqdn = `_acme-challenge.${nodeId}.${env.BASE_DOMAIN}`;
  const existing = await listDnsRecords(env, "TXT", fqdn);
  const quoted = `"${txtValue}"`;
  let deleted = 0;
  for (const rec of existing) {
    if (!txtValue || rec.content === txtValue || rec.content === quoted) {
      await cfApi<unknown>(env, "DELETE", `/zones/${env.CF_ZONE_ID}/dns_records/${rec.id}`);
      deleted++;
    }
  }
  return jsonResponse({ ok: true, fqdn, deleted });
}

async function handleHostRegister(env: Env, nodeId: string, body: Record<string, unknown>): Promise<Response> {
  const rawIps = Array.isArray(body.ips) ? body.ips : [];
  const maxIps = Number.parseInt(env.MAX_IPS_PER_NODE || "8", 10);
  const uniqueIps: string[] = [];
  for (const entry of rawIps) {
    if (typeof entry !== "string") continue;
    const ip = entry.trim();
    if (!isAllowedPrivateLanIpv4(ip)) {
      return jsonResponse(
        { error: `IP '${ip}' is not an allowed private RFC1918 or Tailscale/CGNAT IPv4 address` },
        400
      );
    }
    if (!uniqueIps.includes(ip)) {
      uniqueIps.push(ip);
    }
  }
  if (uniqueIps.length === 0) {
    return jsonResponse({ error: "At least one private LAN or Tailscale IPv4 address is required" }, 400);
  }
  if (uniqueIps.length > maxIps) {
    return jsonResponse({ error: `At most ${maxIps} IPs may be registered per node` }, 400);
  }

  const hosts: string[] = [];
  for (const ip of uniqueIps) {
    const label = ip.replace(/\./g, "-");
    const fqdn = `${label}.${nodeId}.${env.BASE_DOMAIN}`;
    const existing = await listDnsRecords(env, "A", fqdn);
    const payload = {
      type: "A",
      name: fqdn,
      content: ip,
      ttl: 300,
      proxied: false,
    };
    if (existing.length > 0) {
      if (existing[0].content !== ip || existing[0].proxied) {
        await cfApi<CloudflareDnsRecord>(
          env,
          "PUT",
          `/zones/${env.CF_ZONE_ID}/dns_records/${existing[0].id}`,
          payload
        );
      }
    } else {
      await cfApi<CloudflareDnsRecord>(env, "POST", `/zones/${env.CF_ZONE_ID}/dns_records`, payload);
    }
    hosts.push(fqdn);
  }

  return jsonResponse({
    ok: true,
    nodeId,
    baseDomain: env.BASE_DOMAIN,
    wildcardDomain: `*.${nodeId}.${env.BASE_DOMAIN}`,
    hosts,
  });
}

const SECURITY_TXT = [
  "Contact: mailto:security@getkompile.com",
  "Contact: mailto:abuse@getkompile.com",
  "Policy: https://direct.getkompile.com/abuse",
  "Canonical: https://direct.getkompile.com/.well-known/security.txt",
  "Expires: 2028-12-31T23:59:59Z",
  "",
].join("\n");

const ABUSE_HTML = `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>Kompile Direct — LAN HTTPS Service &amp; Abuse Reporting</title>
  <style>
    body { font-family: system-ui, -apple-system, sans-serif; max-width: 720px; margin: 48px auto; padding: 0 20px; line-height: 1.6; color: #1f2937; }
    code { background: #f3f4f6; padding: 2px 6px; border-radius: 4px; }
    h1, h2 { color: #111827; }
  </style>
</head>
<body>
  <h1>Kompile Direct (<code>*.direct.getkompile.com</code>)</h1>
  <p>Kompile Direct provides private-network DNS resolution and Let's Encrypt DNS-01 certificate validation for self-hosted <a href="https://getkompile.com">Kompile</a> installations.</p>
  <ul>
    <li>Only private RFC 1918 LAN IPv4 addresses (<code>10.0.0.0/8</code>, <code>172.16.0.0/12</code>, <code>192.168.0.0/16</code>) and CGNAT/Tailscale addresses (<code>100.64.0.0/10</code>) are permitted.</li>
    <li>Publicly routable IP addresses are strictly rejected.</li>
    <li>Each installation is isolated under a cryptographically derived node namespace (<code>&lt;node-id&gt;.direct.getkompile.com</code>).</li>
  </ul>
  <h2>Abuse &amp; Security Reporting</h2>
  <p>To report abuse, phishing, policy violations, or security issues involving any <code>*.direct.getkompile.com</code> subdomain:</p>
  <ul>
    <li>Abuse reports: <a href="mailto:abuse@getkompile.com">abuse@getkompile.com</a></li>
    <li>Security reports: <a href="mailto:security@getkompile.com">security@getkompile.com</a></li>
    <li>RFC 9116 security metadata: <a href="/.well-known/security.txt">/.well-known/security.txt</a></li>
  </ul>
</body>
</html>
`;

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const pathname = url.pathname;

    if (request.method === "GET" && pathname === "/.well-known/security.txt") {
      return new Response(SECURITY_TXT, {
        status: 200,
        headers: {
          "content-type": "text/plain; charset=utf-8",
          "cache-control": "public, max-age=3600",
        },
      });
    }

    if (request.method === "GET" && (pathname === "/" || pathname === "/abuse")) {
      return new Response(ABUSE_HTML, {
        status: 200,
        headers: {
          "content-type": "text/html; charset=utf-8",
          "cache-control": "public, max-age=3600",
        },
      });
    }

    if (request.method === "GET" && pathname === "/v1/health") {
      return jsonResponse({
        status: "ok",
        service: "kompile-direct-broker",
        baseDomain: env.BASE_DOMAIN,
      });
    }

    if (request.method !== "POST") {
      return jsonResponse({ error: "Method not allowed" }, 405);
    }

    if (!env.CF_DNS_TOKEN || !env.CF_ZONE_ID || !env.BASE_DOMAIN) {
      return jsonResponse({ error: "Broker misconfigured (missing CF_DNS_TOKEN / CF_ZONE_ID / BASE_DOMAIN)" }, 500);
    }

    const bodyBuffer = await request.arrayBuffer();
    const bodyBytes = new Uint8Array(bodyBuffer);
    if (bodyBytes.length > 16_384) {
      return jsonResponse({ error: "Request body too large" }, 413);
    }

    const maxSkew = Number.parseInt(env.MAX_TIMESTAMP_SKEW_SECONDS || "300", 10);
    const auth = await authenticateNode(request, pathname, bodyBytes, maxSkew);
    if (!auth.ok) {
      return auth.response;
    }

    let body: Record<string, unknown>;
    try {
      const text = new TextDecoder().decode(bodyBytes).trim();
      body = text ? (JSON.parse(text) as Record<string, unknown>) : {};
    } catch {
      return jsonResponse({ error: "Invalid JSON body" }, 400);
    }

    try {
      if (pathname === "/v1/challenge/present") {
        return await handleChallengePresent(env, auth.nodeId, body);
      }
      if (pathname === "/v1/challenge/cleanup") {
        return await handleChallengeCleanup(env, auth.nodeId, body);
      }
      if (pathname === "/v1/host/register") {
        return await handleHostRegister(env, auth.nodeId, body);
      }
      return jsonResponse({ error: "Not found" }, 404);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      return jsonResponse({ error: message }, 502);
    }
  },
};
