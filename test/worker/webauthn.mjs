// A passkey in software, for the tests: it makes and uses its key the
// way a phone does, so the Worker's checks run on real signatures.
// Only what the site asks for: no attestation, a CBOR attestation
// object, ES256 (and EdDSA), DER signatures.

const enc = new TextEncoder();

export function b64url(bytes) {
  let s = '';
  for (const b of new Uint8Array(bytes)) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function fromB64url(text) {
  const s = atob(text.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (text.length % 4)) % 4));
  return Uint8Array.from(s, (c) => c.charCodeAt(0));
}

function concat(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) { out.set(p, at); at += p.length; }
  return out;
}

function head(major, n) {
  if (n < 24) return Uint8Array.of((major << 5) | n);
  if (n < 256) return Uint8Array.of((major << 5) | 24, n);
  return Uint8Array.of((major << 5) | 25, n >> 8, n & 255);
}

// CBOR of integers, byte strings, text and maps (a JS Map keeps integer keys).
export function cbor(value) {
  if (typeof value === 'number') return value >= 0 ? head(0, value) : head(1, -1 - value);
  if (typeof value === 'string') { const b = enc.encode(value); return concat(head(3, b.length), b); }
  if (value instanceof Uint8Array) return concat(head(2, value.length), value);
  const entries = value instanceof Map ? [...value] : Object.entries(value);
  return concat(head(5, entries.length), ...entries.flatMap(([k, v]) => [cbor(k), cbor(v)]));
}

async function sha256(bytes) {
  return new Uint8Array(await crypto.subtle.digest('SHA-256', typeof bytes === 'string' ? enc.encode(bytes) : bytes));
}

// r and s (64 bytes) as the DER sequence authenticators send.
function der(raw) {
  const int = (x) => {
    let i = 0;
    while (i < x.length - 1 && x[i] === 0) i++;
    x = x.slice(i);
    if (x[0] & 0x80) x = concat(Uint8Array.of(0), x);
    return concat(Uint8Array.of(2, x.length), x);
  };
  const body = concat(int(raw.slice(0, 32)), int(raw.slice(32)));
  return concat(Uint8Array.of(0x30, body.length), body);
}

export async function authenticator({ alg = -7, counting = false } = {}) {
  const ed = alg === -8;
  const keys = await crypto.subtle.generateKey(ed ? { name: 'Ed25519' } : { name: 'ECDSA', namedCurve: 'P-256' },
    true, ['sign', 'verify']);
  const jwk = await crypto.subtle.exportKey('jwk', keys.publicKey);
  const rawId = crypto.getRandomValues(new Uint8Array(16));
  const id = b64url(rawId);
  let count = 0;
  const counter = () => { if (counting) count += 1; return Uint8Array.of(count >>> 24, (count >> 16) & 255, (count >> 8) & 255, count & 255); };
  const cose = ed
    ? new Map([[1, 1], [3, -8], [-1, 6], [-2, fromB64url(jwk.x)]])
    : new Map([[1, 2], [3, -7], [-1, 1], [-2, fromB64url(jwk.x)], [-3, fromB64url(jwk.y)]]);
  let user = null;

  return {
    id,
    get user() { return user; },
    // navigator.credentials.create(), answered as JSON for the site
    async create(options, { origin, flags = 0x45, tamper = {} } = {}) {
      user = options.user.id;
      const clientData = enc.encode(JSON.stringify({ type: 'webauthn.create', challenge: options.challenge, origin, crossOrigin: false, ...tamper }));
      const authData = concat(await sha256(tamper.rpId || options.rp.id), Uint8Array.of(flags), counter(), new Uint8Array(16),
        Uint8Array.of(rawId.length >> 8, rawId.length & 255), rawId, cbor(cose));
      const attestationObject = cbor({ fmt: 'none', attStmt: {}, authData });
      return { id, rawId: id, type: 'public-key',
        response: { clientDataJSON: b64url(clientData), attestationObject: b64url(attestationObject) } };
    },
    // navigator.credentials.get()
    async get(options, { origin, flags = 0x05, tamper = {} } = {}) {
      const clientData = enc.encode(JSON.stringify({ type: 'webauthn.get', challenge: options.challenge, origin, crossOrigin: false, ...tamper }));
      const authData = concat(await sha256(options.rpId), Uint8Array.of(flags), counter());
      const signed = concat(authData, await sha256(clientData));
      let signature = new Uint8Array(await crypto.subtle.sign(ed ? 'Ed25519' : { name: 'ECDSA', hash: 'SHA-256' }, keys.privateKey, signed));
      if (!ed) signature = der(signature);
      if (tamper.signature) signature[signature.length - 1] ^= 1;
      return { id, rawId: id, type: 'public-key',
        response: { clientDataJSON: b64url(clientData), authenticatorData: b64url(authData), signature: b64url(signature), userHandle: user } };
    },
  };
}
