(ns creajump.worker.site
  "The Durable Object class of a site, `Site`: one Object for the whole
   site (named \"site\"), the single writer of its events
   (`creajump.site`) and of two tables beside them:

     personal   what visitors gave: a comment's name and text, a
                subscriber's email address and link token. Outside the
                log, so that erasing a person's data erases it.
     counters   likes, views and the visitors each partner sent: counts
                that change with every visit and decide nothing.

   Only the Worker reaches it (`creajump.worker`). Every method takes
   and answers transit JSON text. Nothing here awaits, which keeps the
   Object the single writer."
  (:require ["cloudflare:workers" :as cf]
            [clojure.string :as str]
            [cljf.x :refer [defclass]]
            [creajump.site :as site]
            [creajump.text :as text]
            [worker-event-sourcing.store :as store]))

(def durable-object cf/DurableObject)

(def side-tables
  ["create table if not exists personal (id text primary key, kind text not null, email text, token text, name text, body text, mailed_at integer)"
   "create index if not exists personal_email on personal (email)"
   "create index if not exists personal_token on personal (token)"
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

(def resend-after
  "How long a requested subscription waits before another confirmation
   mail may go to the same address, in milliseconds."
  (* 10 60 1000))

(def unconfirmed-days
  "How long an address that was never confirmed is kept."
  7)

(defn- expire!
  "Deletes the addresses that were never confirmed within
   `unconfirmed-days`."
  [^js ctx now]
  (let [at (.toISOString (js/Date. (- now (* unconfirmed-days 24 60 60 1000))))]
    (doseq [subscriber-id (site/unconfirmed-before (sql ctx) at)]
      (execute! ctx {:command/type :subscriber/expire :subscriber/id subscriber-id})
      (store/exec! (sql ctx) "delete from personal where id = ?" subscriber-id))))

(defn subscribe!
  "An email address asks to subscribe. Answers what to send: a
   confirmation (`:token`), or nothing (`:send false`) when it is
   confirmed already or a mail went out a moment ago. The visitor is
   told the same either way, so nobody learns whether an address is
   subscribed."
  [^js ctx {:keys [email now]}]
  (expire! ctx now)
  (let [db (sql ctx)
        email (str/lower-case email)
        found (first (store/select db "select p.id, p.token, p.mailed_at, s.status from personal p join subscribers s on s.id = p.id where p.kind = 'subscriber' and p.email = ?" email))]
    (cond
      (= "confirmed" (:status found)) {:send false}

      (and found (< (- now (or (:mailed_at found) 0)) resend-after)) {:send false}

      found (do (store/exec! db "update personal set mailed_at = ? where id = ?" now (:id found))
                {:send true :token (:token found)})

      :else (let [subscriber-id (id)
                  token (str (random-uuid) (random-uuid))]
              (store/exec! db "insert into personal (id, kind, email, token, mailed_at) values (?, 'subscriber', ?, ?, ?)"
                           subscriber-id email token now)
              (let [decision (execute! ctx {:command/type :subscriber/request :subscriber/id subscriber-id})]
                (if (:error decision)
                  (do (store/exec! db "delete from personal where id = ?" subscriber-id) decision)
                  {:send true :token token}))))))

(defn- subscriber-by-token
  [db token]
  (when (and (string? token) (<= 64 (count token) 100))
    (first (store/select db "select id from personal where kind = 'subscriber' and token = ?" token))))

(defn confirm!
  [^js ctx {:keys [token]}]
  (if-some [found (subscriber-by-token (sql ctx) token)]
    (let [decision (execute! ctx {:command/type :subscriber/confirm :subscriber/id (:id found)})]
      (if (:error decision) decision {:confirmed true}))
    {:error "This link is no longer good: subscribe again."}))

(defn leave!
  "The subscriber's address is deleted, not kept."
  [^js ctx {:keys [token]}]
  (if-some [found (subscriber-by-token (sql ctx) token)]
    (let [decision (execute! ctx {:command/type :subscriber/leave :subscriber/id (:id found)})]
      (if (:error decision)
        decision
        (do (store/exec! (sql ctx) "delete from personal where id = ?" (:id found))
            {:left true})))
    {:left true}))

(defn subscribers
  "The confirmed addresses with their leave tokens: for the export and
   for mail to all of them."
  [^js ctx _]
  (store/select (sql ctx) "select p.email, p.token, s.at from personal p join subscribers s on s.id = p.id where s.status = 'confirmed' order by s.at"))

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
   counts, partners with what they sent, subscriber counts."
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
     :subscribers (site/subscriber-counts db)}))

(defn piece
  [^js ctx {:keys [piece-id]}]
  {:piece (site/piece-by-id (sql ctx) piece-id)
   :settings (site/settings-of (sql ctx))})

(defn known
  [^js ctx {:keys [piece-id]}]
  {:known (site/known? (sql ctx) piece-id)})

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
   "subscribe" subscribe!
   "confirm" confirm!
   "leave" leave!
   "subscribers" subscribers
   "count" count!
   "overview" overview
   "piece" piece
   "known" known
   "partners" partners})

(defn call
  "The method `name` with its argument, both as transit text."
  [^js ctx name text]
  (if-some [f (get calls name)]
    (store/encode (f ctx (store/decode text)))
    (throw (ex-info (str "No such method: " name) {:name name}))))

(defclass Site
  (extends durable-object)
  (constructor [this ctx env]
    (super ctx env)
    (store/schema! (.-storage ctx) site/domain)
    (doseq [statement side-tables]
      (store/exec! (.-sql (.-storage ctx)) statement)))
  Object
  (execute [this text]
    (store/encode (execute! (.-ctx this) (store/decode text))))
  ;; not `call`: a stub's call would be Function.prototype.call
  (ask [this name text]
    (call (.-ctx this) name text)))
