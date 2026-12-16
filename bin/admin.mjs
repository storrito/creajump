#!/usr/bin/env node
// One call of the admin API for the coding agent, with a key for this job
// only (bin/agent-key.mjs): nothing secret on this computer, nothing in
// the chat. Prints the answer as JSON.
//
//   node bin/admin.mjs GET overview
//   node bin/admin.mjs POST settings '{"settings":{"name":"Noa","language":"en"}}'
//   node bin/admin.mjs POST partners '{"domain":"jay.example"}'
//
// The calls are listed in src/creajump/worker/admin.cljs and team.cljs.
import { agentConfig, agentFetch } from './agent-key.mjs';

const [method, path, body] = process.argv.slice(2);
if (!method || !path) {
  console.error('Usage: node bin/admin.mjs GET|POST|DELETE <path> [<JSON body>]');
  process.exit(2);
}
const response = await agentFetch(await agentConfig(), path, {
  method: method.toUpperCase(),
  headers: { 'content-type': 'application/json' },
  body,
});
const text = await response.text();
console.log(text);
if (!response.ok) process.exit(1);
