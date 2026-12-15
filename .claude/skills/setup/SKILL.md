---
name: setup
description: Set up a creator's own creajump site in their Cloudflare account, from nothing to the first video on their domain. Use when the creator says "set up my site", on the first run in a fresh copy of this repo, or when site.json does not exist yet.
---

# Set up a creajump site

You set up the creator's own video site in their own Cloudflare account. They own all
of it: the domain, the account, the videos, the followers. Work through the steps in
order. Do every step you can yourself; stop only for what only the creator can do
(sign up, pay, sign in, their legal details), and then say exactly what to click.

Keep the creator informed in short, plain sentences. No jargon without a one-line
explanation. Say what it costs before anything that costs money.

## Guiding through Cloudflare's dashboard

Assume the creator has never used Cloudflare. Its dashboard is full of technical words,
so walk them through it one step at a time: what to open, where to click, what to type,
then wait until they say it is done. Check the result yourself where you can
(`npx wrangler whoami`, `npx wrangler r2 bucket list`) before the next step.

If you can use their browser (Claude in Chrome, tools named `mcp__claude-in-chrome__*`),
offer to do the clicking: open each page in a new tab of their Chrome, go to the right
place and fill in what is not secret. In Claude Code without those tools, tell the
creator once that if they have the Claude in Chrome extension they can restart with
`claude --chrome` and you will click through the dashboard for them; otherwise go on by
text.

Never type a password, a card number, a security code or a one-time code, and never
click the final button that pays or accepts terms. Take them to that field or button,
say what it is for, and let the creator do it. Then go on.

## 0. Tools

Check, and install what is missing (ask before installing system packages):

- Node.js 20 or later (`node -v`), git, ffmpeg (`ffmpeg -version`, for publishing videos)
- Java 17 or later for the build: `npx cljf setup-java` installs one into a cache folder
- `npm install`, then `npm test` and `npm run build`: both must pass before going on

## 1. Ask the creator, in one message

1. The site's name (shown on the site) and their handle (like `ana.daily`; the site stores it without the @)
2. Which address: a new domain to buy (recommended: short, their name), a domain they
   already own, a subdomain of one they own (like `videos.example.com`), or no domain
   for now (a free `…workers.dev` address; a domain can follow later)
3. The country they live in (for the legal pages) and the site's language: one of
   the 20 in `src/creajump/languages.cljs` (visitors whose browser asks for another of
   them get that one; the legal pages are written in the site's language)
4. Optional: an accent colour for the site's buttons (like `#2b4bff`), so the site
   looks like theirs

Everything runs on Cloudflare's free plan.

## 2. Cloudflare account

Go through these one at a time, as described in "Guiding through Cloudflare's dashboard".

1. **Sign up** (skip if they have an account): https://dash.cloudflare.com/sign-up. The
   creator types their email and a new password, then confirms the email Cloudflare
   sends. Free; the free plan is all the site needs.
2. **Add a card**: Manage Account → Billing → Payment methods. Explain first: R2, the
   video storage, asks for one even for its free tier (10 GB storage and the reads of
   about a million views a month are free; there are no download fees). Nothing is
   charged below that.
3. **Switch on R2**: R2 Object Storage in the dashboard's menu → Enable (the free tier
   is the default). Until this is done, creating the bucket in step 4 fails with
   code 10042.
4. **Let this computer in**: `npx wrangler login` opens Cloudflare in the browser; the
   creator checks it is their account and clicks Allow. `npx wrangler whoami` then
   shows the account id, which some steps below need (`<account id>`).
- Some steps call Cloudflare's API with the same login:
  `TOKEN=$(npx wrangler auth token | tail -1)` and
  `-H "authorization: Bearer $TOKEN"` on `https://api.cloudflare.com/client/v4/…`.

## 3. Domain

The domain has to be a zone in this Cloudflare account.

- **New domain**: Dashboard → Domain Registration → Register Domains. Cloudflare sells
  at cost (a .com is about 10 US$ a year). Search the names with the creator, tell the
  price, and let them confirm and pay. It is a zone in the account at once.
- **A domain they own elsewhere** (also for a subdomain of it): Dashboard → Add a
  domain → Free plan. Cloudflare copies the DNS records it finds. Go through the list
  with the creator before switching: email (MX, SPF/TXT records) and any existing
  website must be there, or they stop working. Then the creator changes the
  nameservers at their current registrar to the two Cloudflare shows. It is active
  when the dashboard says so (minutes to hours); check with
  `dig NS <domain> +short`.

- **No domain for now**: the site answers at `https://creajump.<subdomain>.workers.dev`.
  If the account has no workers.dev subdomain yet, pick one with the creator (their
  handle works; it must be free on all of Cloudflare) and set it:
  `curl -s -X PUT …/accounts/<account id>/workers/subdomain -d '{"subdomain":"<name>"}'`
  (with the token and `content-type: application/json`). A new subdomain needs a few
  minutes before it answers (until then: TLS handshake errors). Skip step 5: the
  videos go through the Worker (`"media": ""`), fine for a start. Use the
  workers.dev host as the domain in steps 7 and 9, and `"domains": []` in `site.json`.

Note the zone id (the domain's Overview page, right column, "Zone ID"): step 5 needs it.

## 4. Storage and the first deploy

```sh
npx wrangler r2 bucket create creajump-media
```

Write `site.json` (see `bin/deploy.mjs` for the fields) with `worker` "creajump",
`domains` [the domain], the rest empty for now, and deploy:

```sh
npm run deploy
```

The site answers at the domain now, still empty. If the creator runs more than one
site in one account, each gets its own `worker` name and bucket (change
`bucket_name` in a copy of the config only then).

## 5. Media domain

Videos are served straight from the bucket under `media.<domain>`: cheapest, cached,
no Worker involved.

```sh
npx wrangler r2 bucket domain add creajump-media --domain media.<domain> --zone-id <zone id>
```

Set `"media": "https://media.<domain>"` in `site.json`.

## 6. The admin key

```sh
node -e "console.log(require('crypto').randomBytes(32).toString('hex'))"
```

Set it as a secret (`npx wrangler secret put ADMIN_TOKEN --name <worker>`, paste the
key when asked, or pipe it in), and write `.site.env`:

```
SITE_URL=https://<domain>
ADMIN_TOKEN=<the key>
```

`.site.env` is not committed. The creator's admin link is
`https://<domain>/admin#key=<the key>`: they open it once on their phone and on their
computer, the page keeps the key, and they bookmark `https://<domain>/admin`. Tell
them to keep the key private: whoever has it can change the site.

## 7. Spam protection for comments (Turnstile, free)

Create the widget through the API (the login has the permission for it):

```sh
curl -s -X POST "https://api.cloudflare.com/client/v4/accounts/<account id>/challenges/widgets" \
  -H "authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"name":"creajump","domains":["<domain>"],"mode":"managed"}'
```

The answer holds `sitekey` and `secret` (keep the secret out of the chat and out of
files that get committed; pipe it straight into the command below). If the call is
refused: Dashboard → Turnstile → Add widget, same name, hostname and mode.

- Site key → `"turnstileSiteKey"` in `site.json`
- Secret key → `npx wrangler secret put TURNSTILE_SECRET --name <worker>`

Without Turnstile, comments wait for the creator's approval instead of appearing at
once.

## 8. Notifications for followers (free)

Visitors follow with one tap and get a browser notification of every new video. The
site sends them itself (Web Push), signed with its own key:

```sh
KEY=$(node bin/push-key.mjs)
printf '%s' "$KEY" | npx wrangler secret put VAPID_PRIVATE_KEY --name <worker>
printf "VAPID_PRIVATE_KEY='%s'\n" "$KEY" >> .site.env
```

Tell the creator to save the key (the line in `.site.env`) in their password manager:
the followers' browsers know the site by it. Never make a new one for a running site:
every follower would have to follow again. Without it, the site has no Follow button
for notifications (bookmarking still works).

On an iPhone a visitor can follow only once the site is on their home screen; the
Follow sheet says how. A square profile picture makes a good home screen icon: the
admin page turns the uploaded picture into one.

## 9. Deploy with all settings, then fill in the site

```sh
npm run deploy
```

Then set the site's settings through the admin API (or let the creator do it on the
admin page):

```sh
source .site.env
curl -s -X POST "$SITE_URL/admin/api/settings" -H "authorization: Bearer $ADMIN_TOKEN" \
  -H 'content-type: application/json' \
  -d '{"settings":{"name":"…","handle":"…","bio":"…","domain":"<domain>","language":"en"}}'
```

The profile picture: admin page → Settings → Picture.

## 10. Legal pages

The site needs a legal notice (imprint) and a privacy policy where the creator lives.
The code is built so that nothing needs a consent banner (no cookies, no tracking).

- **Germany / Austria / EU, German**: `legal/de/imprint.html`, `legal/de/privacy.html`.
- **EU, English**: `legal/en/imprint.html`, `legal/en/privacy.html`.
- **Elsewhere**: start from the English pages and adapt them to the country's rules
  (what a site owner must publish, the privacy law that applies, its authority). Say
  clearly that this is a draft, not legal advice, and what the creator should check.

Ask the creator for what the pages need: full legal name, postal address (in Germany
a real address where letters reach them; a business address service is an option if
they do not want their home address public), contact email, VAT id or company register
entry if they have one. Look up the data protection authority responsible for them.

Fill in every `{{…}}`, keep the `[[…]]` parts that apply (without the brackets),
delete the others, check nothing is left with `grep -n '{{\|\[\[' public/*.html`, and
save them as `public/imprint.html` and `public/privacy.html`. Deploy again.

If anything in this copy of the site was changed to collect or send more data, say it
in the privacy policy too.

## 11. Videos

- One video: `node bin/publish.mjs <file> --caption "…"` (it converts the file for the
  web with ffmpeg, makes a poster and uploads both). Followers get a notification a
  minute later; `--quiet` publishes without one.
- The archive: the creator requests their data download (Instagram: Settings → Accounts
  Center → Your information and permissions → Download your information → JSON, with
  media; TikTok: Settings → Account → Download your data → JSON). When the zip arrives,
  unzip it, run `node bin/import.mjs instagram|tiktok <folder> --dry-run`, show the
  creator the list, then run it without `--dry-run`. It can be run again: it skips what
  is there. An import notifies nobody.

## 12. Partners

Explain the jump network in two sentences: creators who connect show each other's
videos in their feeds, and each site sends back as many visitors as it gets. Ask
whether they know a creator with a creajump site; connect on the admin page →
Partners (the other side accepts on theirs).

## 13. Done

Commit `site.json` and `public/imprint.html`, `public/privacy.html` in the creator's
copy (never `.site.env`). Then tell the creator, short:

- their site address and the admin bookmark
- how to publish ("tell me: publish this video")
- that updates are "update the site"
- what it costs them per month (the domain per year; 0 US$ on the free plan; more
  only with very large audiences)
- to keep the notification key in their password manager
