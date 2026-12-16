#!/usr/bin/env node
// A link to log in to the admin with a passkey: for the creator at the end
// of the setup, for a new team member, or for someone who lost their
// passkeys. It opens in the browser, where the page shows a QR code to
// scan with the phone (or the passkey goes on that computer), and it is
// printed too.
//
//   node bin/invite.mjs --name "Noa"                  the creator, an owner, valid 10 minutes
//   node bin/invite.mjs --name "Sam" --role publisher --hours 24
//   node bin/invite.mjs --member <id>                 a new passkey for a member (list: --list)
//   node bin/invite.mjs --list                        the members and their passkeys
//   add --no-open to only print the link
//
// It works through the creator's Cloudflare login (bin/agent-key.mjs).
// The link works once.
import { execFile } from 'node:child_process';
import { renderUnicodeCompact } from 'uqr';
import { agentConfig, agentFetch } from './agent-key.mjs';

function args(argv) {
  const o = { role: 'owner', minutes: 10, open: true };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--name') o.name = argv[++i];
    else if (a === '--role') o.role = argv[++i];
    else if (a === '--member') o.member = argv[++i];
    else if (a === '--hours') o.minutes = Math.round(Number(argv[++i]) * 60);
    else if (a === '--minutes') o.minutes = Number(argv[++i]);
    else if (a === '--list') o.list = true;
    else if (a === '--no-open') o.open = false;
  }
  return o;
}

async function call(config, method, path, body) {
  const response = await agentFetch(config, path, {
    method,
    headers: { 'content-type': 'application/json' },
    body: body && JSON.stringify(body),
  });
  const answer = await response.json();
  if (!response.ok) throw new Error(answer.error || `HTTP ${response.status}`);
  return answer;
}

function open(link) {
  const [command, ...rest] = process.platform === 'darwin' ? ['open']
    : process.platform === 'win32' ? ['cmd', '/c', 'start', '']
    : ['xdg-open'];
  execFile(command, [...rest, link], () => {});
}

const o = args(process.argv.slice(2));
if (!o.list && !o.name && !o.member) {
  console.error('Usage: node bin/invite.mjs --name "<their name>" [--role owner|publisher] [--hours 24] | --member <id> | --list');
  process.exit(2);
}
const config = await agentConfig();
if (o.list) {
  const { members, invites } = await call(config, 'GET', 'team');
  if (!members.length) console.log('No members yet: make the first with --name.');
  for (const m of members) console.log(`${m.id}  ${m.name} (${m.role})  passkeys: ${m.passkeys.map((p) => p.label).join(', ') || 'none'}`);
  for (const i of invites) console.log(`open invite: ${i.name} (${i.role}) until ${new Date(i.expires).toLocaleString()}`);
} else {
  const body = o.member ? { member: o.member, minutes: o.minutes } : { name: o.name, role: o.role, minutes: o.minutes };
  const { link, expires } = await call(config, 'POST', 'team/invites', body);
  console.log(renderUnicodeCompact(link, { border: 2 }));
  console.log(link);
  console.log(`Valid once, until ${new Date(expires).toLocaleTimeString()}.`);
  if (o.open) open(link);
}
