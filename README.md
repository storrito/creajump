# creajump

Your videos on your own domain. A feed that works like TikTok's, except the site belongs
to you and nobody can ban you from it.

## Get your own site

Paste this prompt into Claude Code, Codex or another coding agent that can run commands
on your computer:

```
Set up my own video site with creajump: https://github.com/storrito/creajump
Clone it, read its CLAUDE.md and guide me through the setup step by step.
I may not have a Cloudflare account yet.
```

You don't need to know Cloudflare. The agent walks you through it one step at a time,
from opening the account to your first video. It does what it can itself and stops only
for what you have to do: signing up, typing your password and your card, and saying yes
before anything costs money.

If you use Claude Code with the Claude in Chrome extension, start it with
`claude --chrome`. Then Claude opens the Cloudflare pages in your browser and clicks
through them for you, and you only type your password and your card.

Plan about an hour. You end up with your site on your own domain, or on a free
workers.dev address to start with, plus spam protection, notifications, your legal pages
and your first video. After that you tell the agent "publish this video", "move my
TikTok videos over" or "update the site".

## Why

If you make videos for a living, your income depends on an app that can switch you off.
At their size the platforms moderate mostly by machine, and a machine doesn't know who
you are or what you meant. It matches a pattern and acts. An appeal takes days, if
anyone answers it.

Big accounts aren't safe either. In January 2026 Dylan Page, "News Daddy", one of the
largest news creators on TikTok with over 18 million followers, stepped away from the
app. He cited growing censorship and falling views: "Sometimes I feel like I'm at war
with the platform that is supposed to be my ally"
([Digiday](https://digiday.com/media/tiktok-moderation-has-pushed-some-news-creators-to-the-limit)).
If it can happen to him, it can happen to anyone.

A website of your own fixes the part that hurts most. Your domain points where you say.
Your videos sit in storage you pay for. Your followers follow your site, not an account
inside someone else's app. If Instagram or TikTok drops you tomorrow, the site and the
people who follow it are still there the day after.

So why doesn't every creator have one? Until recently it meant hiring a developer or
learning far too much: hosting, video encoding, spam, push notifications, privacy law,
a legal notice. creajump puts all of it in one repository that a coding agent like
Claude Code or Codex can read and set up for you, in your own Cloudflare account. You
answer a few questions and do the few things only you can do, like adding a card. The
agent does the rest.

## The open web, no gatekeepers

There is no creajump server. Each site runs in its creator's own Cloudflare account and
talks to other creators' sites directly, over plain HTTP, one domain to another. We
publish the code under the MIT license, and that is our whole part in it. We couldn't
cut anyone off if we wanted to.

You do need a host, and here it is Cloudflare. That's a dependency and we won't pretend
otherwise. But a host isn't an editor. Cloudflare doesn't rank your videos or decide
who gets to see them.

## Visitors need no account

Visitors swipe up and down through your videos, like them and comment with just a name.
A tap on Follow asks the browser for permission, and from then on every new video
arrives as a notification. There's no login and no app to install. The site sets
no cookies and loads nothing from ad or tracking companies, so it needs no consent
banner.

The page around your videos speaks the 20 most spoken languages, from Hindi to Hausa.
Each visitor gets their own, and Arabic and Urdu read right to left. Claude wrote the
translations and no native speaker has checked them yet, so corrections are welcome.

## How people find you

A site of your own doesn't come with an algorithm that shows you to strangers. That is
the real price of leaving the platforms, and the jump network is how we try to pay it.

You connect with other creators who run creajump. After a few of your videos, six
unless you pick another number, your feed shows one of theirs. A visitor swipes
sideways to jump to that creator's site and swipes back to return. Each site sends
visitors to its partners in proportion to what they send back, so a big creator who
connects with a small one doesn't just give traffic away.

## Bring your archive

Request your data download from Instagram or TikTok, and creajump imports your videos
with their original dates, in their original order. Do it before you need it.

## What it costs

The software is free. You pay Cloudflare directly, if anything.

- A .com costs about 10 US$ a year at Cloudflare's registrar. You can start without one.
- Up to roughly a million views a month, Cloudflare's free plan covers it.
- Past that, the Workers Paid plan is 5 US$ a month plus a few dollars per ten million
  views.

These are estimates from Cloudflare's price list in December 2026. Your dashboard shows
the real numbers.

## Who makes it

We're the small team behind [Storrito](https://storrito.com) and
[storrito.ai](https://storrito.ai), which help creators make and post videos for
Instagram and TikTok. We don't think you should leave those apps. We think you shouldn't
depend on them alone. Every feed has a small "creajump" link under its buttons, which is
how visitors find this project to make a site of their own. You're free to remove it.

## For developers and coding agents

[docs/technical.md](docs/technical.md) has the technical side: how sites find and
connect to each other, the stack, the tests. [CLAUDE.md](CLAUDE.md) is what a coding
agent reads first ([AGENTS.md](AGENTS.md) points Codex and others there), and
[docs/events.md](docs/events.md) lists every event a site records.

## License

MIT, see [LICENSE](LICENSE).
