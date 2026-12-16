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
| "Connect with @someone" | Admin page → Partners, or `POST /admin/api/partners {"domain": "…"}` |
| "Show me new comments" | Admin page → Comments (held ones wait for a decision) |
| "How many follow me" | Admin page → Followers |
| "Change name, bio, picture, jump after N videos" | Admin page → Settings |

The admin page is `https://<domain>/admin`; the setup gives the creator a link with
their key (`/admin#key=…`) to bookmark on their phone. `.site.env` holds `SITE_URL`,
`ADMIN_TOKEN` and the copy of `VAPID_PRIVATE_KEY` for the scripts; it is never
committed.

The creator's own settings for deploying are in `site.json` (committed in their copy);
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

`VAPID_PRIVATE_KEY` (made by `node bin/push-key.mjs`) is how followers' browsers know
the site. Never replace it on a running site: with a new key every follower has to
follow again. Keep the copy in `.site.env`, and tell the creator to keep one in their
password manager.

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
  guard (Turnstile + Workers AI), push (notifications), partners, the Durable Object.
- `src/creajump/push.cljs` — Web Push encryption and signing (RFC 8291, RFC 8292),
  tested against the RFC's example; `public/sw.js` — the service worker that shows
  the notifications.
- `src/creajump/client.cljs` + `client/*` — the feed page; `admin.cljs` + `admin/*` —
  the admin page.
- `bin/` — publish, import, deploy and push-key scripts (Node, no build step).
- `legal/` — templates for the legal pages.

Checks: `npm test` (domain, Node), `npm run test:bin` (scripts), `npm run check`
(build, then the Worker's API inside workerd), `npm run lint` (brackets).
Run locally: `npm run dev`, then `http://127.0.0.1:8787` (admin: set `ADMIN_TOKEN`
in `.dev.vars`; following: `VAPID_PRIVATE_KEY` there too).

## Writing style

Short, plain sentences in code comments, docs and anything the creator or a visitor
reads. Name things by what they are for the person reading.
