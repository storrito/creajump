# creajump

A creator's own TikTok-like video feed, on their own domain, in their own Cloudflare
account. Visitors swipe up and down through the creator's videos without an account,
like and comment with just a name, and follow to get a browser notification of every
new video (no account, no email). Creators who
connect with each other show each other's videos in their feeds (the jump network).

How it works underneath (the site, the jump network, the free plan's limits, the
stack): `docs/technical.md`.

You are most likely the Claude of a creator who wants their own site. The creator may
not be technical: do the work, explain in plain words, ask only what only they can
decide or do (paying, signing in, their legal details).

## What the creator asks for, and where it is

| The creator says | Do |
|---|---|
| "Set up my site" / first run | Follow `.claude/skills/setup/SKILL.md` step by step |
| "Publish this video" | `node bin/publish.mjs <file> --caption "…"` (followers get a notification a minute later; `--quiet` for none) |
| "Move my Instagram / TikTok videos over" | `node bin/import.mjs instagram\|tiktok <unzipped export> --dry-run`, show the list, then run it without `--dry-run` |
| "Update the site" | `git pull`, `npm install`, `npm test`, `npm run deploy` |
| "Connect with @someone" | Admin page → Partners, or `node bin/admin.mjs POST partners '{"domain":"…"}'` |
| "Add Sam to my team" | Admin page → Team → Invite someone, or `node bin/invite.mjs --name "Sam" --role publisher --hours 24` |
| "I lost my passkey" / "a new passkey link" | `node bin/invite.mjs --list`, then `node bin/invite.mjs --member <their id>` (10 minutes, once) |
| "Show me new comments" | Admin page → Comments (held ones wait for a decision) |
| "How many follow me" | Admin page → Followers |
| "Change name, bio, picture, jump after N videos" | Admin page → Settings |

The admin page is `https://<domain>/admin` ("Creator login" in the site's About
sheet). The creator and their team log in with passkeys, made with a one-time link
from `bin/invite.mjs` or an owner's invite on the Team tab. Owners can do everything;
publishers post videos and look after comments.

## Keys: none on this computer

No key to the site is stored in this copy or on this computer, so a lost or stolen
laptop gives nobody the site. The scripts (`bin/admin.mjs`, `publish.mjs`,
`import.mjs`, `invite.mjs`) get a key for each job through the creator's Cloudflare
login: a random key with its expiry, set as the Worker's secret `AGENT_KEY`, used and
forgotten (`bin/agent-key.mjs`). It takes about ten seconds per job. Do not print the
key, write it to a file or call the admin API with curl and a key of your own.

The Cloudflare login itself (`npx wrangler login`) is stored on this computer and can
do far more than the site's admin. So:

## After a job

When a job that used the Cloudflare login is done (setup, publish, import, an invite,
an update), ask the creator once per conversation, in plain words: "Should I log this
computer out of Cloudflare? Then nobody who gets this laptop can change your site or
your Cloudflare account. Next time, you click Allow once more." If yes:
`npx wrangler logout`. If they say to stay logged in, do not ask again in this
conversation.

## A site from before passkeys

An update that brings passkeys ends the old admin link (`/admin#key=…`). After
deploying it: put the address from `.site.env` (`SITE_URL`) into `site.json` as
`"url"`, run `node bin/invite.mjs --name "<the creator's name>"` so they get their
passkey, then `npx wrangler secret delete ADMIN_TOKEN --name <worker>` and delete
`.site.env` (the notification key in it stays on the Worker as `VAPID_PRIVATE_KEY`).

The creator's own settings for deploying are in `site.json` (committed in their copy:
nothing secret in it);
`npm run deploy` reads it. Their legal pages are `public/imprint.html` and
`public/privacy.html`. Upstream never ships these three files, so `git pull` does not
conflict with them.

## Costs, kept low on purpose

- Pages, scripts and styles are static assets: free, they never run the Worker.
- Videos and pictures come from R2 through the bucket's own domain
  (`media.<domain>`): no egress fees, cached by Cloudflare, no Worker request.
- The Worker runs only for `/api/*`, `/admin/api/*`, `/p/<id>`, the partner card and
  the home screen manifest; the feed answer is cached for 30 s.
- Notifications go straight from the site to each browser's push service (Web Push):
  no push provider, no email service. 40 followers per run of the Durable Object's
  alarm, within the Free plan's limits.
- Views and likes are sent in one batch per visit, not one request per video.

Keep it that way: do not serve videos through the Worker in production (set the media
domain), do not add per-view requests, do not add analytics that phone home.

## Privacy, by construction

No cookies, no tracking, no third-party fonts or scripts. Turnstile loads only when a
visitor opens the comment form. Visitors' personal data (a comment's name and text, a
follower's push address) is kept outside the event log so it can really be deleted. If
you add anything that collects or sends data elsewhere (a newsletter service, an
embed, analytics), update `public/privacy.html` in the same change and tell the
creator.

## The key of the notifications

`VAPID_PRIVATE_KEY` (made by `node bin/push-key.mjs`, piped straight into
`wrangler secret put`) is how followers' browsers know the site. It is kept only as the
Worker's secret. Never replace it on a running site and never delete the Worker: with
a new key every follower has to follow again.

## The creajump link

The small "creajump" link under the buttons on the right (to creajump.com) is how this
free project is found. A creator may remove it (`credit-link` in
`src/creajump/client/view.cljs`); do it when they ask, without arguing.

## How it is built

ClojureScript, compiled by Clojurific (`cljf`, needs Java 17+: `npx cljf setup-java`
installs one), with Replicant for the pages and worker-event-sourcing for the data.

- `src/creajump/site.cljs` — the domain: commands, events, read model (pure, tested
  under Node). Event types are listed in `docs/events.md`; a new one is a one-way door.
- `src/creajump/worker.cljs` — the Worker's routes; `worker/*` — admin API, media,
  guard (Turnstile + Workers AI), push (notifications), partners, the Durable Object,
  logins: passkeys checked with WebCrypto (`auth`, `passkey`, `cbor`), members,
  sessions and invites (`logins`, `team`).
- `src/creajump/push.cljs` — Web Push encryption and signing (RFC 8291, RFC 8292),
  tested against the RFC's example; `public/sw.js` — the service worker that shows
  the notifications.
- `src/creajump/client.cljs` + `client/*` — the feed page; `admin.cljs` + `admin/*` —
  the admin page.
- `bin/` — publish, import, invite, admin, deploy and push-key scripts (Node, no build
  step); `agent-key.mjs` gets the key for a job.
- `legal/` — templates for the legal pages.

Checks: `npm test` (domain, Node), `npm run test:bin` (scripts), `npm run check`
(build, then the Worker's API inside workerd), `npm run lint` (brackets).
Run locally: `npm run dev`, then `http://localhost:8787` (passkeys need `localhost`,
not an IP). For the admin, put `AGENT_KEY=<expiry ms>.<random>` in `.dev.vars` and make
yourself an invite with `SITE_URL=http://localhost:8787 AGENT_KEY=… node bin/invite.mjs
--name Me`; following needs `VAPID_PRIVATE_KEY` there too.

## Writing style

Short, plain sentences in code comments, docs and anything the creator or a visitor
reads. Name things by what they are for the person reading.
