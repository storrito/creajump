# Events

A site's history is a log of events in its Durable Object (worker-event-sourcing).
An event, once written, stays: its type and its fields are a one-way door, because
every site that ever ran keeps them and every later version has to read them. A new
event type or a new field gets an entry here first.

Every event also carries what the store adds: `:event/number`, `:event/at` (when it
happened) and `:event/command-id`.

What the events do not hold, on purpose:

- **Visitors' personal data.** A comment's name and text, a subscriber's email address
  and their link token live in the `personal` table next to the log. An event names a
  comment or subscriber by its id only. Erasing a person's data deletes their row there;
  the log keeps only that an anonymous comment or subscription existed.
- **Counts.** Likes, views and the visitors each partner sent change with every visit and
  decide nothing: plain counters in the `counters` table.

## Site

### `:site/configured`
The creator changed settings. `:settings` holds only the changed ones, as stored text:
`{:name "…" :handle "…" :bio "…" :avatar "media/…" :domain "example.com" :language "en"
:jump-after "6" :comments-open "true"}` (any subset).

## Pieces (the creator's videos)

### `:piece/published`
A video went on the site.
- `:piece/id` — made by the site (a UUID) or by an import (`ig-…`, `tt-…`, from the
  video's place in the export, so an import that runs again skips it)
- `:video` — `{:key "media/….mp4" :type "video/mp4" :width :height :duration :bytes}`
- `:poster` — `{:key "media/….jpg"}`, optional
- `:caption` — text, at most 2,200 characters, may be empty
- `:source` — `"upload"`, `"import:instagram"`, `"import:instagram-story"`, `"import:tiktok"`
- `:original-at` — when it was first posted elsewhere (ISO 8601), optional; the feed
  sorts by it, so an imported archive keeps its order

### `:piece/changed`
The caption changed. `:piece/id`, `:caption`.

### `:piece/removed`
The creator took the video down; its files are deleted from the bucket. `:piece/id`.
The id stays taken: an import does not bring it back.

## Comments

### `:comment/added`
A visitor commented. `:comment/id`, `:piece/id`, `:status` and, unless visible, `:reason`.
- `:status` `"visible"` — shown at once
- `:status` `"held"` — waits for the creator; `:reason` `"link"` (it has a link) or
  `"unchecked"` (the bot check or the AI check could not run, or the AI's answer was
  unclear)
- `:status` `"hidden"` — not shown; `:reason` `"bot"` (Turnstile failed) or `"filter"`
  (the AI judged it unsafe)

### `:comment/hidden`
No longer shown. `:comment/id`, `:reason`: `"creator"` or `"reports"` (the third report
hides it until the creator decides).

### `:comment/shown`
The creator showed a held or hidden comment; its reports start again from zero.
`:comment/id`.

### `:comment/reported`
A visitor reported it. `:comment/id`.

### `:comment/erased`
Its name and text were deleted for good (the creator's decision, or the commenter's
request). `:comment/id`.

## Subscribers (email)

### `:subscriber/requested`
Someone asked to get new videos by email; a confirmation mail went out.
`:subscriber/id`.

### `:subscriber/confirmed`
They clicked the link in the confirmation mail (double opt-in). `:subscriber/id`.

### `:subscriber/left`
They unsubscribed; their address is deleted. `:subscriber/id`.

### `:subscriber/expired`
Not confirmed within 7 days; the address is deleted. `:subscriber/id`.

## Partners (connected creators)

A connection exists when both sites list each other in `/.well-known/creajump.json`.
The other site is named by its domain.

### `:partner/offered`
This site's creator asked another site to connect. `:domain`.

### `:partner/offer-received`
Another site asked to connect; its card was read and it lists this site. `:domain`,
`:name` (its creator's name from its card, optional).

### `:partner/connected`
Both sides want it: from now on each shows the other's videos. `:domain`, `:name`
(optional, when the other side's card was read).

### `:partner/declined`
This site's creator turned an offer down. `:domain`. The other site may ask again.

### `:partner/removed`
The connection ended, on either side (the other site no longer lists this one, or this
creator removed it). `:domain`.
