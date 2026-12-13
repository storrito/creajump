#!/usr/bin/env node
// Makes the site's key for notifications to followers (VAPID): a new
// P-256 key as JWK text, printed and nothing else.
//
//   node bin/push-key.mjs
//
// The setup stores it as the Worker's secret VAPID_PRIVATE_KEY and in
// .site.env. Keep a copy somewhere safe, like a password manager: the
// followers' browsers know the site by this key, and with a new one
// every follower has to follow again.
import { generateKeyPairSync } from 'node:crypto';

export function pushKey() {
  const { privateKey } = generateKeyPairSync('ec', { namedCurve: 'P-256' });
  const { kty, crv, x, y, d } = privateKey.export({ format: 'jwk' });
  return JSON.stringify({ kty, crv, x, y, d });
}

if (import.meta.url === `file://${process.argv[1]}`) {
  process.stdout.write(`${pushKey()}\n`);
}
