# creajump

**Your videos, on your own domain.** A TikTok-like feed that you own: your domain, your
Cloudflare account, your videos, your followers. No platform can ban you from your
own site.

- Visitors swipe up and down through your videos, like and comment with just a name.
  One tap on Follow, and every new video comes as a notification from their browser:
  no account, no email, no app, no cookies, no tracking. The site sends the
  notifications itself, with no push service to pay.
- **The jump network**: connect with other creators, and your feeds show each other's
  videos. A visitor swipes sideways to jump to the other creator's site and back. Each
  site sends back as many visitors as it gets.
- Bring your archive: import your Instagram or TikTok data download, in its original
  order and with the original dates.
- Comments appear at once; spam and abuse are filtered by Turnstile and an AI check in
  your own account. Visitors can report, you decide.
- Legal pages for your country, written by your Claude from templates (EU/German base
  included). Built so no consent banner is needed.

## Start

You need a computer with [Claude Code](https://claude.com/claude-code) and about an hour.

1. Open a free Cloudflare account: https://dash.cloudflare.com/sign-up
2. Get this repository: `git clone https://github.com/storrito/creajump && cd creajump`
3. Start Claude Code in it and say: **"Set up my site"**

Your Claude follows [the setup](.claude/skills/setup/SKILL.md): it registers or connects
your domain, creates the storage, deploys, sets up spam protection and notifications, writes
your legal pages with you and publishes your first videos. It asks you only for what
only you can do: signing in, paying, your legal details.

Afterwards, tell it "publish this video", "move my TikTok videos over" or "update the
site".

## What it costs

You pay Cloudflare directly; this project is free (MIT).

- **Domain**: at cost at Cloudflare's registrar, about 10 US$ a year for a .com.
- **Up to roughly a million views a month**: 0 US$ on Cloudflare's free plan. Pages are
  static files (free and unlimited), videos come from R2 with no download fees, and the
  Worker runs only a few times per visit. Notifications to followers cost nothing
  extra: one small request per follower and video.
- **Much larger audiences**: the Workers Paid plan (5 US$ a month), then a few dollars
  per further ten million views, mostly R2 reads and Worker requests.

These are estimates from Cloudflare's list prices (December 2026); your dashboard shows
the real numbers.

## How the jump network works

Every site publishes a card at `/.well-known/creajump.json`:

```json
{"creajump": 1, "domain": "ana.example", "name": "Ana", "handle": "ana.daily",
 "avatar": "https://media.ana.example/media/….jpg", "feed": "/api/feed",
 "language": "en", "partners": ["ben.example"]}
```

Two sites are connected when each lists the other. To ask, a site adds the other to its
card and calls `POST https://<other>/api/partners/notify {"from": "<own domain>"}`; the
other site reads the card and shows the offer to its creator. Removing a partner works
the same way. There is no central server: we could not cut anyone off if we wanted to.

A feed shows a partner's video after every N of its own (the creator picks N, default 6),
choosing partners in proportion to the visitors each one sent. Views of a partner's
videos are reported to the partner (`POST /api/visits`, numbers only).

## Develop

ClojureScript with [Clojurific](https://github.com/WhimsicalCode/clojurific),
[Replicant](https://replicant.fun) and
[worker-event-sourcing](https://github.com/maxweber/worker-event-sourcing), on
Cloudflare Workers, Durable Objects (SQLite), R2, Workers AI and Turnstile; Web Push
(RFC 8291, RFC 8292) without a push provider.
Node 20+ and Java 17+ (`npx cljf setup-java`).

```sh
npm install
npm test           # the domain, under Node
npm run test:bin   # the publish and import scripts
npm run check      # build, then the Worker's API inside workerd
npm run dev        # http://127.0.0.1:8787
```

[CLAUDE.md](CLAUDE.md) explains the layout; [docs/events.md](docs/events.md) lists every
event a site records.

## License

MIT, see [LICENSE](LICENSE). The small "storrito" link on the feed is how people find
this project; you may remove it.
