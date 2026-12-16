#!/usr/bin/env node
// Builds the site and deploys it to the creator's Cloudflare account with
// the creator's own settings from site.json, so wrangler.jsonc stays as
// it comes from the project and `git pull` brings updates without a
// conflict.
//
//   node bin/deploy.mjs            build, then deploy
//   node bin/deploy.mjs --dry-run  build and show what would be deployed
//
// site.json (written by the setup, committed in the creator's copy):
//   {
//     "worker": "creajump",                  the Worker's name in the account
//     "url": "https://example.com",          where the scripts reach the site
//     "domains": ["example.com"],            where the site answers
//     "media": "https://media.example.com",  the bucket's own domain, or ""
//     "turnstileSiteKey": "0x4AAAA…"         Turnstile's public key, or ""
//   }
// Nothing secret is in it. TURNSTILE_SECRET and VAPID_PRIVATE_KEY are set
// once with `npx wrangler secret put` and stay; AGENT_KEY is set for each
// job by the scripts (bin/agent-key.mjs).
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';

export function deployArgs(site) {
  const args = ['deploy', '--name', site.worker || 'creajump'];
  for (const domain of site.domains || []) args.push('--domain', domain);
  const vars = {
    MEDIA_ORIGIN: site.media || '',
    TURNSTILE_SITE_KEY: site.turnstileSiteKey || '',
  };
  for (const [key, value] of Object.entries(vars)) args.push('--var', `${key}:${value}`);
  return args;
}

function main() {
  const dryRun = process.argv.includes('--dry-run');
  if (!existsSync('site.json')) {
    console.error('There is no site.json yet: the setup writes it (see .claude/skills/setup/SKILL.md).');
    process.exit(2);
  }
  const site = JSON.parse(readFileSync('site.json', 'utf8'));
  execFileSync('npm', ['run', '-s', 'build'], { stdio: 'inherit' });
  const args = deployArgs(site);
  if (dryRun) args.push('--dry-run');
  console.log(`npx wrangler ${args.join(' ')}`);
  execFileSync('npx', ['wrangler', ...args], { stdio: 'inherit' });
}

if (import.meta.url === `file://${process.argv[1]}`) main();
