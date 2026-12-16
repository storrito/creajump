(ns creajump.worker.site
  "The Durable Object class of a site, `Site`: one Object for the whole
   site (named \"site\"), the single writer of its events
   (`creajump.site`) and of the tables beside them:

     personal   what visitors wrote: a comment's name and text. Outside
                the log, so that erasing a person's data erases it.
     followers  the browsers that get a notification of a new piece:
                the address at their push service and their keys.
     outbox     the pieces whose notifications are still to go out, and
                how far they got.
     counters   likes, views and the visitors each partner sent: counts
                that change with every visit and decide nothing.
     members, passkeys, sessions, invites, challenges
                who may use the admin (`creajump.worker.logins`).

   Only the Worker reaches it (`creajump.worker`). Every method takes
   and answers transit JSON text. Nothing here awaits but the alarm,
   which sends the notifications and touches no event: the Object stays
   the single writer of its log."
  (:require ["cloudflare:workers" :as cf]
            [clojure.string :as str]
            [cljf.x :refer [defclass]]
            [creajump.site :as site]
            [creajump.worker.logins :as logins]
            [creajump.worker.media :as media]
            [creajump.worker.push :as push]
            [worker-event-sourcing.store :as store]))

(def durable-object cf/DurableObject)

(def side-tables
  ["create table if not exists personal (id text primary key, kind text not null, name text, body text)"
   "create table if not exists followers (id integer primary key, endpoint text not null unique, p256dh text not null, auth text not null, at integer not null)"
   "create table if not exists outbox (piece_id text primary key, origin text not null, after integer not null default 0, due integer not null)"
   "create table if not exists counters (kind text not null, key text not null, n integer not null default 0, primary key (kind, key))"])

(defn- sql [^js ctx] (.-sql (.-storage ctx)))
(defn- storage [^js ctx] (.-storage ctx))

(defn- execute!
  [^js ctx command]
  (store/execute! (storage ctx) site/domain command))

(defn- counts
  "Counter `kind` as key to count."
  [db kind]
  (into {} (map (juxt :key :n)) (store/select db "select key, n from counters where kind = ?" kind)))

(defn- received
  [db]
  (counts db "received"))

(defn feed
  "What a visitor's page needs: the settings, a page of pieces with
   their counts, and the connected partners with what each sent."
  [^js ctx {:keys [after]}]
  (let [db (sql ctx)
        likes (counts db "like")
        comments (site/comment-counts db)
        from (received db)]
    {:settings (site/settings-of db)
     :pieces (mapv (fn [piece]
                     (assoc piece
                            :likes (get likes (:id piece) 0)
                            :comments (get comments (:id piece) 0)))
                   (site/pieces db after))
     :partners (mapv (fn [{:keys [domain name]}]
                       {:domain domain :name name :received (get from domain 0)})
                     (site/partners db "connected"))}))

(defn- id [] (str (random-uuid)))

(defn add-comment!
  "A visitor's comment, its fate already decided by the filter. The
   personal row is written first and taken back if the command is
   refused, in the same call, so neither is ever left alone."
  [^js ctx {:keys [piece-id name body status reason]}]
  (let [db (sql ctx)
        comment-id (id)]
    (store/exec! db "insert into personal (id, kind, name, body) values (?, 'comment', ?, ?)" comment-id name body)
    (let [decision (execute! ctx (cond-> {:command/type :comment/add :comment/id comment-id
                                          :piece/id piece-id :status status}
                                   reason (assoc :reason reason)))]
      (if (:error decision)
        (do (store/exec! db "delete from personal where id = ?" comment-id)
            decision)
        {:comment {:id comment-id :name name :body body :status status
                   :at (:event/at (first (:events decision)))}}))))

(defn comments
  "The visible comments of a piece, oldest first."
  [^js ctx {:keys [piece-id]}]
  (store/select (sql ctx)
                (str "select c.id, p.name, p.body, c.at from comments c join personal p on p.id = c.id "
                     "where c.piece_id = ? and c.status = 'visible' order by c.at limit 500")
                piece-id))

(defn admin-comments
  "The newest comments of every status, for the creator."
  [^js ctx _]
  (store/select (sql ctx)
                (str "select c.id, c.piece_id, c.status, c.reason, c.reports, c.at, p.name, p.body "
                     "from comments c join personal p on p.id = c.id order by c.at desc limit 500")))

(defn erase-comment!
  [^js ctx {:keys [comment-id]}]
  (let [decision (execute! ctx {:command/type :comment/erase :comment/id comment-id})]
    (when-not (:error decision)
      (store/exec! (sql ctx) "delete from personal where id = ? and kind = 'comment'" comment-id))
    decision))

(defn follow!
  "A browser follows the site, or renews its address: `replaces` is
   the address it had."
  [^js ctx {:keys [subscription replaces now]}]
  (let [db (sql ctx)
        {:keys [endpoint p256dh auth]} subscription]
    (when (and (string? replaces) (not= replaces endpoint))
      (store/exec! db "delete from followers where endpoint = ?" replaces))
    (store/exec! db (str "insert into followers (endpoint, p256dh, auth, at) values (?, ?, ?, ?) "
                         "on conflict (endpoint) do update set p256dh = excluded.p256dh, auth = excluded.auth")
                 endpoint p256dh auth now)
    {:following true}))

(defn unfollow!
  "The browser's address is deleted, not kept."
  [^js ctx {:keys [endpoint]}]
  (store/exec! (sql ctx) "delete from followers where endpoint = ?" endpoint)
  {:following false})

(defn- follower-count
  [db]
  (:n (first (store/select db "select count(*) as n from followers"))))

(def notify-delay
  "How long after publishing the notification goes out, in
   milliseconds: time to fix a caption or take the piece down, and for
   the feed the edge keeps (`creajump.worker/feed-max-age`) to show it."
  (* 60 1000))

(def batch-size
  "Followers per run of the alarm. Each is one request, and the Workers
   Free plan allows 50 per run."
  40)

(defn- schedule!
  "The alarm set to when the next notification is due, or none."
  [^js ctx]
  (if-some [due (:due (first (store/select (sql ctx) "select min(due) as due from outbox")))]
    (.setAlarm (storage ctx) due)
    (.deleteAlarm (storage ctx))))

(defn notify!
  "The followers will hear of the piece `piece-id`, which opens at
   `origin`, in `notify-delay`."
  [^js ctx {:keys [piece-id origin now]}]
  (let [db (sql ctx)]
    (if (site/piece-by-id db piece-id)
      (do (store/exec! db "insert into outbox (piece_id, origin, after, due) values (?, ?, 0, ?) on conflict (piece_id) do nothing"
                       piece-id origin (+ now notify-delay))
          (schedule! ctx)
          {:queued true})
      {:queued false})))

(defn- absolute
  [origin u]
  (if (and u (str/starts-with? u "/")) (str origin u) u))

(defn- send-batch!
  "Sends the notification of the job's piece to the next batch of
   followers; forgets the ones whose browser no longer takes them."
  [^js ctx ^js env {:keys [piece_id] :as job} piece key followers now]
  (let [db (sql ctx)
        settings (site/settings-of db)
        ;; the site's own domain, even when the piece came in through another address
        origin (if-some [domain (:domain settings)] (str "https://" domain) (:origin job))
        message (push/message {:settings settings :piece piece :origin origin
                               :icon (absolute origin (media/url env (:avatar settings)))})]
    (-> (push/authorizations key followers origin now)
        (.then (fn [headers]
                 (js/Promise.all
                  (clj->js (map #(push/send! % message (get headers (push/audience (:endpoint %)))) followers)))))
        (.then (fn [outcomes]
                 (doseq [[follower outcome] (map vector followers outcomes)]
                   (when (= :gone outcome)
                     (store/exec! db "delete from followers where id = ?" (:id follower))))
                 (if (< (count followers) batch-size)
                   (store/exec! db "delete from outbox where piece_id = ?" piece_id)
                   (store/exec! db "update outbox set after = ? where piece_id = ?" (:id (last followers)) piece_id)))))))

(defn alarm!
  "One batch of the notifications that are due, then the alarm set
   again while any are left. A piece taken down meanwhile, or a site
   without its key, notifies nobody."
  [^js ctx ^js env]
  (let [db (sql ctx)
        now (js/Date.now)
        job (first (store/select db "select piece_id, origin, after from outbox where due <= ? order by due limit 1" now))
        piece (when job (site/piece-by-id db (:piece_id job)))
        key (push/site-key env)
        followers (when (and piece key)
                    (vec (store/select db "select id, endpoint, p256dh, auth from followers where id > ? order by id limit ?"
                                       (:after job) batch-size)))]
    (cond
      (nil? job) (schedule! ctx)

      (empty? followers)
      (do (store/exec! db "delete from outbox where piece_id = ?" (:piece_id job))
          (schedule! ctx))

      :else
      (-> (send-batch! ctx env job piece key followers now)
          (.catch (fn [^js e] (js/console.error "notifications failed" (.-stack e))))
          (.then (fn [_] (schedule! ctx)))))))

(def count-limit
  "The most one visit may add to one counter: a page that reports more
   is lying or broken."
  200)

(defn count!
  "Adds a visit's counts: likes and views of the site's pieces, and the
   visitors partners sent. A piece that does not exist and a site that
   is no connected partner are left out."
  [^js ctx {:keys [likes views received]}]
  (let [db (sql ctx)
        connected (set (map :domain (site/partners db "connected")))
        piece? (fn [piece-id] (and (string? piece-id) (some? (site/piece-by-id db piece-id))))
        add! (fn [kind key n]
               (when (and (int? n) (pos? n))
                 (store/exec! db "insert into counters (kind, key, n) values (?, ?, ?) on conflict (kind, key) do update set n = n + excluded.n"
                              kind key (min n count-limit))))]
    (doseq [[piece-id n] likes] (when (piece? (name piece-id)) (add! "like" (name piece-id) n)))
    (doseq [[piece-id n] views] (when (piece? (name piece-id)) (add! "view" (name piece-id) n)))
    (doseq [[domain n] received] (when (contains? connected (name domain)) (add! "received" (name domain) n)))
    {:counted true}))

(defn overview
  "The creator's view of the site: settings, every piece with its
   counts, partners with what they sent, how many follow."
  [^js ctx _]
  (let [db (sql ctx)
        likes (counts db "like")
        views (counts db "view")
        comments (site/comment-counts db)
        from (received db)]
    {:settings (site/settings-of db)
     :pieces (mapv (fn [piece]
                     (assoc piece :likes (get likes (:id piece) 0) :views (get views (:id piece) 0)
                            :comments (get comments (:id piece) 0)))
                   (loop [after nil out []]
                     (let [page (site/pieces db after)]
                       (if (< (count page) site/page-size)
                         (into out page)
                         (recur (:id (peek page)) (into out page))))))
     :partners (mapv (fn [p] (assoc p :received (get from (:domain p) 0))) (site/partners db))
     :followers (follower-count db)}))

(defn piece
  [^js ctx {:keys [piece-id]}]
  {:piece (site/piece-by-id (sql ctx) piece-id)
   :settings (site/settings-of (sql ctx))})

(defn known
  [^js ctx {:keys [piece-id]}]
  {:known (site/known? (sql ctx) piece-id)})

(defn settings
  [^js ctx _]
  {:settings (site/settings-of (sql ctx))})

(defn partners
  [^js ctx _]
  {:settings (site/settings-of (sql ctx))
   :partners (site/partners (sql ctx))})

(def ^:private calls
  {"feed" feed
   "addComment" add-comment!
   "comments" comments
   "adminComments" admin-comments
   "eraseComment" erase-comment!
   "follow" follow!
   "unfollow" unfollow!
   "notify" notify!
   "count" count!
   "overview" overview
   "piece" piece
   "known" known
   "settings" settings
   "partners" partners})

(def ^:private all-calls (merge calls logins/calls))

(defn call
  "The method `name` with its argument, both as transit text."
  [^js ctx name text]
  (if-some [f (get all-calls name)]
    (store/encode (f ctx (store/decode text)))
    (throw (ex-info (str "No such method: " name) {:name name}))))

(defclass Site
  (extends durable-object)
  (constructor [this ctx env]
    (super ctx env)
    (store/schema! (.-storage ctx) site/domain)
    (doseq [statement (concat side-tables logins/tables)]
      (store/exec! (.-sql (.-storage ctx)) statement)))
  Object
  (execute [this text]
    (store/encode (execute! (.-ctx this) (store/decode text))))
  ;; not `call`: a stub's call would be Function.prototype.call
  (ask [this name text]
    (call (.-ctx this) name text))
  (alarm [this]
    (alarm! (.-ctx this) (.-env this))))
