#!/usr/bin/env node
// The coding agent's key for one job, so that no key to the site lives on
// the creator's computer. Each job makes a new random key with its expiry
// in it, "<expiry in ms>.<random>", sets it as the Worker's secret
// AGENT_KEY through the creator's Cloudflare login (wrangler), uses it for
// its requests and forgets it. It is never written to a file, and the
// site refuses it after its expiry (at most a day).
//
// Setting a secret makes Cloudflare roll out the Worker again: about ten
// seconds before the key works, and for a few seconds more some places
// still run the version before, which refuses it. So the key counts as set
// after several answers in a row, and `agentFetch` asks again when a
// request is refused in the key's first 90 seconds.
//
// The site and the Worker come from site.json (written by the setup):
// "url", else the first of "domains"; "worker". SITE_URL in the
// environment wins. AGENT_KEY in the environment is used as it is.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';

export function siteJson() {
  return existsSync('site.json') ? JSON.parse(readFileSync('site.json', 'utf8')) : {};
}

export function siteUrl(site = siteJson(), env = process.env) {
  const url = env.SITE_URL || site.url || (site.domains?.[0] && `https://${site.domains[0]}`);
  if (!url) throw new Error('The site\'s address is missing: set "url" in site.json (the setup writes it).');
  return url.replace(/\/$/, '');
}

export function newAgentKey(ms, now = Date.now()) {
  return `${now + ms}.${randomBytes(24).toString('base64url')}`;
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

const settleMs = 90 * 1000;

// fetch() of the admin API with the job's key: a refusal while the Worker
// is still rolling out is asked again.
export async function agentFetch(config, path, init = {}) {
  for (;;) {
    const response = await fetch(`${config.site}/admin/api/${path}`, {
      ...init,
      headers: { ...(init.headers || {}), authorization: `Bearer ${config.token}` },
    });
    if (response.status !== 401 || Date.now() - (config.since || 0) > settleMs) return response;
    await sleep(2000);
  }
}

// A promise of { site, token, since }: the key set on the Worker and working.
export async function agentConfig({ hours = 1 } = {}) {
  const site = siteJson();
  const url = siteUrl(site);
  if (process.env.AGENT_KEY) return { site: url, token: process.env.AGENT_KEY, since: 0 };
  const key = newAgentKey(Math.min(hours, 23.5) * 3600 * 1000);
  const worker = site.worker || 'creajump';
  console.error(`Setting a key for this job on the Worker "${worker}" (through your Cloudflare login)…`);
  execFileSync('npx', ['wrangler', 'secret', 'put', 'AGENT_KEY', '--name', worker],
    { input: key, stdio: ['pipe', 'ignore', 'inherit'] });
  const since = Date.now();
  let inARow = 0;
  for (let i = 0; i < 60 && inARow < 3; i++) {
    try {
      const response = await fetch(`${url}/admin/api/me`, { headers: { authorization: `Bearer ${key}` } });
      inARow = response.ok ? inARow + 1 : 0;
    } catch { inARow = 0; /* the new version is on its way */ }
    if (inARow < 3) await sleep(inARow ? 1000 : 2000);
  }
  if (inARow >= 3) return { site: url, token: key, since };
  throw new Error(`${url} did not take the new key within 90 seconds. Is this the right Cloudflare account (npx wrangler whoami) and Worker ("worker" in site.json)?`);
}
