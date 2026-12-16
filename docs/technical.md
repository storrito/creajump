# How creajump works

The technical side, for developers and for the Claude that sets up or changes a site.
[CLAUDE.md](../CLAUDE.md) has the layout of the code and what to do for each request of
the creator; [events.md](events.md) lists the events a site records.

## One site

Each site is one Cloudflare Worker in the creator's own account.

- Pages, scripts and the legal texts are static assets, served without running the
  Worker. Only `/api/*`, `/admin/api/*`, `/media/*`, `/p/*`, the card at
  `/.well-known/creajump.json`, the two manifests and the touch icon run it (`run_worker_first` in `wrangler.jsonc`).
- A single Durable Object on SQLite holds the site's state as an event log
  ([worker-event-sourcing](https://github.com/maxweber/worker-event-sourcing)) plus a
  few side tables: visitors' names and comment texts (so erasing them really erases
  them), followers, the outbox of notifications and plain counters.
- Videos, posters and the avatar live in an R2 bucket. With a media domain
  (`media.<domain>`) visitors load them straight from the bucket through Cloudflare's
  cache. Without one, `/media/<key>` streams them through the Worker.
- Comments pass Turnstile, then Llama Guard on Workers AI in the creator's account.
  If either check can't run, the comment waits for the creator.
- Followers get Web Push notifications sent by the site itself: RFC 8291 encryption
  and RFC 8292 (VAPID) signatures with WebCrypto, no push provider. A Durable Object
  alarm sends them in batches of 40 a minute after a video is published.

## Logins

The creator and their team log in to `/admin` with passkeys (WebAuthn). There is no
password, no login service and no key on anyone's computer.

- **Members** have a name and a role: an owner can do everything, a publisher posts
  videos and looks after comments. Members, their passkeys, the logged-in devices
  (sessions), open invites and passkey requests under way are side tables of the
  Durable Object, not events: they come and go with people and devices
  (`worker/logins.cljs`).
- **A passkey is made with an invite**, a one-time link `/admin#invite=<code>`. The
  code stays after the `#`, so it never reaches a server log; the site keeps only its
  SHA-256. An owner's invite lasts a day, the agent's ten minutes by default. On a
  computer the welcome page shows a QR code, so the passkey lands on the phone.
- **The Worker checks passkeys itself** with WebCrypto (`worker/passkey.cljs`,
  `worker/cbor.cljs`): no attestation is asked for, so making a passkey needs no
  certificates; the public key (ES256, EdDSA or RS256) is read from the authenticator
  data and kept as JWK. Logging in checks the signature over the authenticator data
  and the hash of the client data, the origin, the relying party (the host name) and
  that the person was verified (face, fingerprint or PIN). A passkey is bound to its
  host name: after a move to another domain each member makes a new one.
- **A login lasts 30 days after its last use.** The browser keeps a random token; the
  site keeps its SHA-256. Removing a member or a passkey ends its logins at once.
- **The coding agent** gets a key per job: a random key with its expiry
  (`<ms>.<random>`, at most a day), set as the Worker's secret `AGENT_KEY` through the
  creator's Cloudflare login (`bin/agent-key.mjs`). It acts as an owner. Recovery is
  the same path: whoever can log in to the Cloudflare account can make a new invite.

## The jump network

Every site publishes a card at `/.well-known/creajump.json`:

```json
{"creajump": 1, "domain": "ana.example", "name": "Ana", "handle": "ana.daily",
 "avatar": "https://media.ana.example/media/….jpg", "feed": "/api/feed",
 "language": "en", "partners": ["ben.example"]}
```

Two sites are connected when each lists the other. To ask, a site adds the other to its
card and calls `POST https://<other>/api/partners/notify {"from": "<own domain>"}`. The
other site reads the card and shows the offer to its creator, who accepts or declines.
Removing a partner works the same way. No central server takes part.

A feed shows a partner's video after every N of its own (the creator picks N, default
6), and picks partners in proportion to the visitors each one sent. A visitor who jumps
arrives with `?from=<domain>`, so the site can offer the way back. Views and likes of a
partner's videos go to the partner as numbers only (`POST /api/visits`).

The Worker fetches partner sites like any visitor would
(`global_fetch_strictly_public`). Without that flag two sites in one account or zone,
such as two workers.dev sites, can't reach each other (error 1042).

## What runs on the free plan

Measured on a fresh account on Cloudflare's free plan in December 2026:

- Worker requests used 1 to 8 ms of CPU time. The free plan allows 10 ms each.
- Sending one notification to 42 followers took 30 ms in the Durable Object, which has
  a much higher limit (30 s per request).
- At most 50 outside requests per invocation on the free plan, hence batches of 40.

The free plan covers roughly a million views a month. Past that, the Workers Paid plan
(5 US$ a month) adds usage-based prices, mostly R2 reads and Worker requests.

## Languages

The feed and the admin page speak the 20 most spoken languages (Ethnologue 2026,
speakers in all; Egyptian Arabic written as Arabic, so Turkish is the 20th):
English, Mandarin (simplified), Hindi, Spanish, Arabic, French, Bengali, Portuguese,
Indonesian, Urdu, Russian, German, Japanese, Nigerian Pidgin, Marathi, Vietnamese,
Telugu, Swahili, Hausa and Turkish. The list is `src/creajump/languages.cljs`.

- A visitor gets their browser's language if the page speaks it, else the site's
  `language` setting. Arabic and Urdu turn the page right to left (the caption and
  the buttons swap sides; swipes and the arrow buttons keep their directions).
- Words go into the hiccup as `[i18n/k :key params]`, a
  [Replicant alias](https://replicant.fun/tutorials/i18n-alias/) looked up while
  rendering, with the dictionary passed as alias data. Attribute values come from
  `i18n/t`. Dictionaries are [m1p](https://github.com/cjohansen/m1p)'s, `{{:name}}`
  marks a param.
- English is built in (`src/creajump/i18n/en.cljs`). Every other language is
  `public/i18n/<code>.json`, fetched when needed, so a visitor loads one language.
- A test checks that every language has every key with the same params.
- The translations are Claude's; no native speaker has checked them yet. Fixes are
  welcome as pull requests to those JSON files.
- A new language: add it to `languages.cljs` and add its JSON file with every key of
  `en.cljs`. The notification title "New video" is in `languages.cljs` too, because
  the Worker sends it.

## Looks

The setting `accent` (a colour like `#2b4bff`, empty for the default pink) colours the
like heart, the Follow dot, the avatar ring, the "From a partner" badge and the end
card's button. A partner's video in the feed shows the partner's accent, and after a
jump a card names the site the visitor landed on, so a jump is easy to notice.

## Stack

ClojureScript with [Clojurific](https://github.com/WhimsicalCode/clojurific),
[Replicant](https://replicant.fun) and worker-event-sourcing, on Cloudflare Workers,
Durable Objects (SQLite), R2, Workers AI and Turnstile. Node 20 or later and Java 17 or
later for the build (`npx cljf setup-java` installs Java into a cache folder).

```sh
npm install
npm test           # the domain, under Node
npm run test:bin   # the publish and import scripts
npm run check      # build, then the Worker's API inside workerd
npm run dev        # http://localhost:8787
```

CI runs the same four commands on every push to `main` and on pull requests.

## Known gaps

- Two sites from one copy of the repository need two bucket names, and today that means
  editing `bucket_name` in `wrangler.jsonc`, which then conflicts with `git pull`. One
  copy per site avoids it.
- On an iPhone a visitor can follow only after adding the site to the home screen
  (iOS 16.4 or later). The Follow sheet says how.
- Push notifications have been tested end to end in Chrome on the desktop. Firefox,
  Safari and phones are untested so far.
- Passkey logins are tested with software passkeys (the Worker's tests) and Chrome's
  virtual authenticator. Real phones, Windows Hello and password managers are
  untested so far.
- The videos and captions are in whatever language the creator posts them in. Only the
  page around them is translated.
