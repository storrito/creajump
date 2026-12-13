(ns creajump.site
  "The domain of one creator's site, as a worker-event-sourcing domain:
   commands decided against the read model, events folded into it.

   One Durable Object holds one site (`creajump.worker.site`). What the
   events hold is the site's history: its settings, its pieces, the
   comments' fate, the subscribers' state and the partners. What they do
   not hold, on purpose:

   - Personal data of visitors: a comment's name and text, a
     subscriber's email address. Those live in the Object's `personal`
     table, outside the log, so that a person's data can be erased for
     real (GDPR art. 17). An event names the comment or subscriber by
     id only.
   - Counts: likes, views and the visitors a partner sent. They change
     with every visit and decide nothing, so they are plain counters in
     the `counters` table (`creajump.worker.site`), not events.

   docs/events.md describes every event type; a new one is a one-way
   door and gets an entry there."
  (:require [clojure.string :as str]
            [creajump.settings :as settings]
            [creajump.text :as text]
            [worker-event-sourcing.store :refer [select]]))

(def version
  "A new UUID whenever `tables` or `project` change: a site built under
   another version derives its read model again at its first use."
  "3c1d9a5e-8b07-4e43-9f5c-7d2e61a0b4c8")

(def tables
  {"settings" "create table if not exists settings (key text primary key, value text not null)"
   "pieces" (str "create table if not exists pieces ("
                 "id text primary key, video text not null, poster text, caption text not null default '', "
                 "published_at text not null, original_at text, source text not null, removed integer not null default 0)")
   "comments" (str "create table if not exists comments ("
                   "id text primary key, piece_id text not null, status text not null, reason text, "
                   "reports integer not null default 0, at text not null)")
   "subscribers" "create table if not exists subscribers (id text primary key, status text not null, at text not null)"
   "partners" (str "create table if not exists partners ("
                   "domain text primary key, state text not null, name text, at text not null)")})

(defn- refuse [sentence] {:error sentence})

(defn- piece
  [db id]
  (first (select db "select id, removed from pieces where id = ?" id)))

(defn- comment-row
  [db id]
  (first (select db "select id, status, reports from comments where id = ?" id)))

(defn- subscriber
  [db id]
  (first (select db "select id, status from subscribers where id = ?" id)))

(defn- partner
  [db domain]
  (first (select db "select domain, state from partners where domain = ?" domain)))

(def report-limit
  "How many reports hide a comment until the creator has looked at it."
  3)

(defn- decide-configure
  [db {:keys [settings]}]
  (let [problem (settings/problem settings)
        current (into {} (map (juxt :key :value)) (select db "select key, value from settings"))
        changed (into {}
                      (keep (fn [[k v]]
                              (let [stored (settings/encode k v)]
                                (when (not= stored (get current (name k)))
                                  [k v]))))
                      settings)]
    (cond
      problem (refuse problem)
      (empty? changed) {:events []}
      :else {:events [{:event/type :site/configured :settings changed}]})))

(defn- video-problem
  [{:keys [key type width height duration]}]
  (cond
    (not (text/media-key? key)) "The video needs the key its upload answered with."
    (not (#{"video/mp4" "video/webm" "video/quicktime"} type)) "The video is an MP4, a WebM or a QuickTime file (video/mp4, video/webm, video/quicktime)."
    (not (and (pos-int? width) (pos-int? height))) "The video needs its width and height in pixels."
    (not (and (number? duration) (pos? duration) (<= duration 3600))) "The video needs its length in seconds, at most an hour."))

(defn- decide-publish
  [db {:keys [video poster caption original-at source] :as command}]
  (let [id (or (:piece/id command) (str (random-uuid)))]
    (cond
      (piece db id) {:events []}
      (video-problem video) (refuse (video-problem video))
      (and (some? poster) (not (text/media-key? (:key poster)))) (refuse "The poster needs the key its upload answered with.")
      (and (some? caption) (not (string? caption))) (refuse "A caption is text.")
      (> (count (or caption "")) text/caption-limit) (refuse (str "A caption has at most " text/caption-limit " characters."))
      (and (some? original-at) (not (text/instant? original-at))) (refuse "original-at is when it was first posted, as an ISO 8601 time.")
      :else {:events [(cond-> {:event/type :piece/published
                               :piece/id id
                               :video (select-keys video [:key :type :width :height :duration :bytes])
                               :caption (str/trim (or caption ""))
                               :source (or source "upload")}
                        poster (assoc :poster (select-keys poster [:key]))
                        original-at (assoc :original-at original-at))]})))

(defn- decide-change-piece
  [db {:keys [caption] :as command}]
  (let [id (:piece/id command)
        found (piece db id)]
    (cond
      (or (nil? found) (= 1 (:removed found))) (refuse "There is no such piece.")
      (not (string? caption)) (refuse "A caption is text.")
      (> (count caption) text/caption-limit) (refuse (str "A caption has at most " text/caption-limit " characters."))
      :else {:events [{:event/type :piece/changed :piece/id id :caption (str/trim caption)}]})))

(defn- decide-remove-piece
  [db command]
  (let [found (piece db (:piece/id command))]
    (cond
      (nil? found) (refuse "There is no such piece.")
      (= 1 (:removed found)) {:events []}
      :else {:events [{:event/type :piece/removed :piece/id (:piece/id command)}]})))

(def comment-statuses
  "visible: everybody sees it. held: waits for the creator (a link in
   it, or no spam check was possible). hidden: the filter, the reports
   or the creator took it down."
  #{"visible" "held" "hidden"})

(defn- decide-add-comment
  [db {:keys [status reason] :as command}]
  (let [found (piece db (:piece/id command))]
    (cond
      (or (nil? found) (= 1 (:removed found))) (refuse "There is no such piece.")
      (not (text/id? (:comment/id command))) (refuse "A comment needs an id.")
      (comment-row db (:comment/id command)) {:events []}
      (not (comment-statuses status)) (refuse "A comment is visible, held or hidden.")
      :else {:events [(cond-> {:event/type :comment/added
                               :comment/id (:comment/id command)
                               :piece/id (:piece/id command)
                               :status status}
                        reason (assoc :reason reason))]})))

(defn- decide-comment-status
  [db command to event-type]
  (let [found (comment-row db (:comment/id command))]
    (cond
      (nil? found) (refuse "There is no such comment.")
      (= to (:status found)) {:events []}
      :else {:events [(cond-> {:event/type event-type :comment/id (:comment/id command)}
                        (:reason command) (assoc :reason (:reason command)))]})))

(defn- decide-report-comment
  [db command]
  (let [found (comment-row db (:comment/id command))]
    (cond
      (nil? found) (refuse "There is no such comment.")
      (not= "visible" (:status found)) {:events []}
      :else {:events (cond-> [{:event/type :comment/reported :comment/id (:comment/id command)}]
                       (>= (inc (:reports found)) report-limit)
                       (conj {:event/type :comment/hidden :comment/id (:comment/id command) :reason "reports"}))})))

(defn- decide-erase-comment
  [db command]
  (if (comment-row db (:comment/id command))
    {:events [{:event/type :comment/erased :comment/id (:comment/id command)}]}
    {:events []}))

(defn- decide-request-subscription
  [db command]
  (let [id (:subscriber/id command)]
    (cond
      (not (text/id? id)) (refuse "A subscriber needs an id.")
      (subscriber db id) {:events []}
      :else {:events [{:event/type :subscriber/requested :subscriber/id id}]})))

(defn- decide-confirm-subscription
  [db command]
  (let [found (subscriber db (:subscriber/id command))]
    (cond
      (nil? found) (refuse "There is no such subscriber.")
      (= "confirmed" (:status found)) {:events []}
      :else {:events [{:event/type :subscriber/confirmed :subscriber/id (:subscriber/id command)}]})))

(defn- decide-leave
  [db command]
  (if (subscriber db (:subscriber/id command))
    {:events [{:event/type :subscriber/left :subscriber/id (:subscriber/id command)}]}
    {:events []}))

(defn- decide-expire
  [db command]
  (let [found (subscriber db (:subscriber/id command))]
    (if (= "requested" (:status found))
      {:events [{:event/type :subscriber/expired :subscriber/id (:subscriber/id command)}]}
      {:events []})))

(defn- decide-offer-partner
  [db {:keys [domain]}]
  (let [found (partner db domain)]
    (cond
      (not (text/domain? domain)) (refuse "A partner is named by its domain, like example.com.")
      (= domain (get (into {} (map (juxt :key :value)) (select db "select key, value from settings where key = 'domain'")) "domain"))
      (refuse "A site cannot be its own partner.")
      (nil? found) {:events [{:event/type :partner/offered :domain domain}]}
      (= "received" (:state found)) {:events [{:event/type :partner/connected :domain domain}]}
      :else {:events []})))

(defn- decide-receive-offer
  [db {:keys [domain name]}]
  (let [found (partner db domain)]
    (cond
      (not (text/domain? domain)) (refuse "A partner is named by its domain, like example.com.")
      (nil? found) {:events [(cond-> {:event/type :partner/offer-received :domain domain}
                               (text/short-text? name) (assoc :name name))]}
      (= "offered" (:state found)) {:events [(cond-> {:event/type :partner/connected :domain domain}
                                               (text/short-text? name) (assoc :name name))]}
      ;; a declined site may ask again; the creator decides again
      (= "declined" (:state found)) {:events [(cond-> {:event/type :partner/offer-received :domain domain}
                                                (text/short-text? name) (assoc :name name))]}
      :else {:events []})))

(defn- decide-decline-partner
  [db {:keys [domain]}]
  (let [found (partner db domain)]
    (cond
      (nil? found) (refuse "There is no such partner.")
      (= "declined" (:state found)) {:events []}
      :else {:events [{:event/type :partner/declined :domain domain}]})))

(defn- decide-remove-partner
  [db {:keys [domain]}]
  (if (partner db domain)
    {:events [{:event/type :partner/removed :domain domain}]}
    {:events []}))

(defn decide
  "The events of a command, or `{:error sentence}`. Reads the read model
   through `db`, writes nothing. A sentence says what to send instead."
  [db command]
  (case (:command/type command)
    :site/configure (decide-configure db command)
    :piece/publish (decide-publish db command)
    :piece/change (decide-change-piece db command)
    :piece/remove (decide-remove-piece db command)
    :comment/add (decide-add-comment db command)
    :comment/hide (decide-comment-status db command "hidden" :comment/hidden)
    :comment/show (decide-comment-status db command "visible" :comment/shown)
    :comment/report (decide-report-comment db command)
    :comment/erase (decide-erase-comment db command)
    :subscriber/request (decide-request-subscription db command)
    :subscriber/confirm (decide-confirm-subscription db command)
    :subscriber/leave (decide-leave db command)
    :subscriber/expire (decide-expire db command)
    :partner/offer (decide-offer-partner db command)
    :partner/receive-offer (decide-receive-offer db command)
    :partner/decline (decide-decline-partner db command)
    :partner/remove (decide-remove-partner db command)
    (refuse (str "Unknown command " (pr-str (:command/type command)) "."))))

(defn- at [event] (:event/at event))

(defn project
  "The statements that fold one event into the read model: a function
   of the event alone. It sees every event ever written; an unknown type
   throws."
  [event]
  (case (:event/type event)
    :site/configured
    (mapv (fn [[k v]]
            ["insert into settings (key, value) values (?, ?) on conflict (key) do update set value = excluded.value"
             (name k) (settings/encode k v)])
          (:settings event))

    :piece/published
    [["insert into pieces (id, video, poster, caption, published_at, original_at, source) values (?, ?, ?, ?, ?, ?, ?)"
      (:piece/id event)
      (js/JSON.stringify (clj->js (:video event)))
      (get-in event [:poster :key])
      (:caption event)
      (at event)
      (:original-at event)
      (:source event)]]

    :piece/changed [["update pieces set caption = ? where id = ?" (:caption event) (:piece/id event)]]
    :piece/removed [["update pieces set removed = 1 where id = ?" (:piece/id event)]]

    :comment/added
    [["insert into comments (id, piece_id, status, reason, at) values (?, ?, ?, ?, ?)"
      (:comment/id event) (:piece/id event) (:status event) (:reason event) (at event)]]
    :comment/hidden [["update comments set status = 'hidden', reason = ? where id = ?" (:reason event) (:comment/id event)]]
    :comment/shown [["update comments set status = 'visible', reason = null, reports = 0 where id = ?" (:comment/id event)]]
    :comment/reported [["update comments set reports = reports + 1 where id = ?" (:comment/id event)]]
    :comment/erased [["delete from comments where id = ?" (:comment/id event)]]

    :subscriber/requested [["insert into subscribers (id, status, at) values (?, 'requested', ?)" (:subscriber/id event) (at event)]]
    :subscriber/confirmed [["update subscribers set status = 'confirmed', at = ? where id = ?" (at event) (:subscriber/id event)]]
    :subscriber/left [["delete from subscribers where id = ?" (:subscriber/id event)]]
    :subscriber/expired [["delete from subscribers where id = ?" (:subscriber/id event)]]

    :partner/offered [["insert into partners (domain, state, at) values (?, 'offered', ?) on conflict (domain) do update set state = 'offered', at = excluded.at" (:domain event) (at event)]]
    :partner/offer-received [["insert into partners (domain, state, name, at) values (?, 'received', ?, ?) on conflict (domain) do update set state = 'received', name = excluded.name, at = excluded.at" (:domain event) (:name event) (at event)]]
    :partner/connected [["update partners set state = 'connected', name = coalesce(?, name), at = ? where domain = ?" (:name event) (at event) (:domain event)]]
    :partner/declined [["update partners set state = 'declined', at = ? where domain = ?" (at event) (:domain event)]]
    :partner/removed [["delete from partners where domain = ?" (:domain event)]]))

(defn settings-of
  "The site's settings, defaults filled in."
  [db]
  (settings/decode-all (select db "select key, value from settings")))

(defn- piece-of
  [row]
  (cond-> {:id (:id row)
           :video (js->clj (js/JSON.parse (:video row)) :keywordize-keys true)
           :caption (:caption row)
           :published-at (:published_at row)
           :source (:source row)}
    (:poster row) (assoc :poster (:poster row))
    (:original_at row) (assoc :original-at (:original_at row))))

(def page-size
  "How many pieces one read of the feed hands out at most."
  50)

(defn pieces
  "The site's pieces, newest first (by when they were first posted, so
   an imported archive keeps its order; the later stored first among
   equal times), up to `page-size` after the piece `after`."
  ([db] (pieces db nil))
  ([db after]
   (let [order "coalesce(original_at, published_at), rowid"
         rows (if after
                (select db (str "select * from pieces where removed = 0 and (" order
                                ") < (select " order " from pieces where id = ?)"
                                " order by coalesce(original_at, published_at) desc, rowid desc limit ?")
                        after page-size)
                (select db (str "select * from pieces where removed = 0 order by coalesce(original_at, published_at) desc, rowid desc limit ?")
                        page-size))]
     (mapv piece-of rows))))

(defn piece-by-id
  [db id]
  (when-let [row (first (select db "select * from pieces where id = ? and removed = 0" id))]
    (piece-of row)))

(defn known?
  "Whether the site ever had the piece `id`, taken down or not: an
   import that runs again skips it."
  [db id]
  (some? (first (select db "select id from pieces where id = ?" id))))

(defn comment-counts
  "Visible comments per piece id."
  [db]
  (into {} (map (juxt :piece_id :n))
        (select db "select piece_id, count(*) as n from comments where status = 'visible' group by piece_id")))

(defn partners
  "The partners in `state` (connected, offered, received, declined), or
   all."
  ([db] (select db "select domain, state, name, at from partners order by at desc"))
  ([db state] (select db "select domain, state, name, at from partners where state = ? order by at desc" state)))

(defn subscriber-counts
  [db]
  (into {"requested" 0 "confirmed" 0}
        (map (juxt :status :n))
        (select db "select status, count(*) as n from subscribers group by status")))

(defn unconfirmed-before
  "The ids of subscriptions still not confirmed at `at`, an ISO time."
  [db at]
  (mapv :id (select db "select id from subscribers where status = 'requested' and at < ?" at)))

(def domain
  {:version version
   :tables tables
   :decide decide
   :project project
   :queries {}})
