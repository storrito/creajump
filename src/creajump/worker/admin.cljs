(ns creajump.worker.admin
  "The creator's API under /admin/api/, for the admin page and for the
   coding agent: `Authorization: Bearer <session token or AGENT_KEY>`
   (`creajump.worker.auth`). The passkey steps are under auth/, people
   under me/ and team/ (`creajump.worker.team`). Owners and the agent
   may do everything, publishers only what is marked (P).

     GET    overview                        (P) settings, pieces with counts, partners, how many follow
     POST   settings                        {settings: {name, handle, bio, avatar, domain, language, accent, jump-after, comments-open}}
     PUT    files?type=<mime>               (P) a file of at most 20 MiB in one request (poster, avatar); its key
     POST   uploads                         (P) {type} starts a large upload: key, upload-id, part-size
     PUT    uploads/part?key=&upload=&n=    (P) part n (from 1) of it; its etag
     POST   uploads/complete                (P) {key, upload-id, parts: [{part, etag}]}
     GET    pieces/<id>                     (P) {id, known}: whether the site ever had it (imports skip it)
     POST   pieces                          (P) {video: {key, type, width, height, duration, bytes}, poster: {key}, caption, original-at, source, id, notify}
                                            followers hear of a new upload a minute later; not of an
                                            import, of one first posted over 2 days ago, or with notify false
     POST   pieces/<id>                     (P) {caption}
     DELETE pieces/<id>                     (P) takes the piece and its files down
     GET    comments                        (P) the newest comments of every status
     POST   comments/<id>/hide|show|erase   (P)
     POST   partners                        {domain} offers to partner, or accepts an offer
     POST   partners/<domain>/decline|remove"
  (:require [clojure.string :as str]
            [creajump.text :as text]
            [creajump.worker.auth :as auth]
            [creajump.worker.http :as http]
            [creajump.worker.media :as media]
            [creajump.worker.partners :as partners]
            [creajump.worker.push :as push]
            [creajump.worker.stub :as stub]
            [creajump.worker.team :as team]))

(defn- decided
  "The Response for a command's decision."
  [answer]
  (if (:error answer)
    (http/fail 422 (:error answer))
    (http/json 200 {:events (count (:events answer))})))

(defn- run
  [env command]
  (.then (stub/execute env command) decided))

(defn- overview
  [env url]
  (.then (stub/ask env "overview" {})
         (fn [{:keys [settings] :as answer}]
           (http/json 200 (-> answer
                              (assoc :domain (partners/own-domain settings url)
                                     :media-origin (http/secret env "MEDIA_ORIGIN")
                                     :push (some? (push/site-key env))
                                     :turnstile (some? (http/secret env "TURNSTILE_SECRET")))
                              (update :pieces (fn [pieces]
                                                (mapv (fn [p] (assoc p
                                                                     :video-url (media/url env (get-in p [:video :key]))
                                                                     :poster-url (media/url env (:poster p))))
                                                      pieces))))))))

(defn- settings
  [request env]
  (http/with-json request 8192
    (fn [{:keys [settings]}]
      (let [settings (when (map? settings)
                       (cond-> settings
                         (contains? settings :domain) (update :domain text/domain-of)))]
        (run env {:command/type :site/configure :settings settings})))))

(defn- put-file
  [^js request ^js env ^js url]
  (let [type (.get (.-searchParams url) "type")
        declared (js/Number (or (.get (.-headers request) "content-length") "0"))]
    (cond
      (nil? (media/new-key type)) (http/fail 415 (str "type is one of " (str/join ", " (sort (keys media/extensions))) "."))
      (< media/part-size declared) (http/fail 413 "A file this large goes up in parts: POST uploads.")
      :else (.then (media/put-small (.-MEDIA env) type request)
                   (fn [stored] (http/json 201 stored))))))

(defn- start-upload
  [request ^js env]
  (http/with-json request 1024
    (fn [{:keys [type]}]
      (.then (media/start (.-MEDIA env) type)
             (fn [started]
               (if started
                 (http/json 201 started)
                 (http/fail 415 (str "type is one of " (str/join ", " (sort (keys media/extensions))) "."))))))))

(defn- put-part
  [^js request ^js env ^js url]
  (let [params (.-searchParams url)
        key (.get params "key")
        upload-id (.get params "upload")
        n (js/parseInt (.get params "n") 10)]
    (if (and (text/media-key? key) (string? upload-id) (<= 1 n 10000))
      (.then (media/put-part (.-MEDIA env) key upload-id n request)
             (fn [part] (http/json 200 part)))
      (js/Promise.resolve (http/fail 422 "A part needs key, upload and n (from 1).")))))

(defn- complete-upload
  [request ^js env]
  (http/with-json request 262144
    (fn [{:keys [key upload-id parts]}]
      (if (and (text/media-key? key) (string? upload-id) (seq parts))
        (.then (media/complete (.-MEDIA env) key upload-id parts)
               (fn [done] (http/json 200 done)))
        (http/fail 422 "Completing needs key, upload-id and the parts with their etags.")))))

(def news-days
  "A piece first posted longer ago than this is no news: publishing it
   notifies nobody."
  2)

(defn- news?
  "Whether followers should hear of the piece: an upload, posted now or
   lately, unless the creator said not to."
  [{:keys [source original-at notify]} now]
  (and (not (false? notify))
       (contains? #{nil "upload"} source)
       (or (nil? original-at)
           (< (- now (.getTime (js/Date. original-at))) (* news-days 24 60 60 1000)))))

(defn- publish
  [request env ^js url]
  (http/with-json request 16384
    (fn [{:keys [id] :as body}]
      (.then (stub/execute env (cond-> (merge {:command/type :piece/publish}
                                              (select-keys body [:video :poster :caption :original-at :source]))
                                 (text/id? id) (assoc :piece/id id)))
             (fn [answer]
               (let [piece-id (or (some :piece/id (:events answer)) id)
                     published? (boolean (seq (:events answer)))
                     respond #(http/json 201 {:id piece-id :published published? :notify (boolean %)})]
                 (cond
                   (:error answer) (http/fail 422 (:error answer))
                   (and published? (news? body (js/Date.now)))
                   (.then (stub/ask env "notify" {:piece-id piece-id :origin (.-origin url) :now (js/Date.now)})
                          (fn [{:keys [queued]}] (respond queued)))
                   :else (respond false))))))))

(defn- change-piece
  [request env piece-id]
  (http/with-json request 16384
    (fn [{:keys [caption]}]
      (run env {:command/type :piece/change :piece/id piece-id :caption caption}))))

(defn- remove-piece
  "The piece goes from the feed and its files from the bucket: a creator
   who takes a video down means it."
  [^js env ^js ctx piece-id]
  (.then (stub/ask env "piece" {:piece-id piece-id})
         (fn [{:keys [piece]}]
           (.then (stub/execute env {:command/type :piece/remove :piece/id piece-id})
                  (fn [answer]
                    (when (and piece (not (:error answer)))
                      (.waitUntil ctx (js/Promise.all
                                       (clj->js (keep #(media/delete (.-MEDIA env) %)
                                                      [(get-in piece [:video :key]) (:poster piece)])))))
                    (decided answer))))))

(defn- comment-action
  [env comment-id action]
  (case action
    "hide" (run env {:command/type :comment/hide :comment/id comment-id :reason "creator"})
    "show" (run env {:command/type :comment/show :comment/id comment-id})
    "erase" (.then (stub/ask env "eraseComment" {:comment-id comment-id}) decided)
    (js/Promise.resolve (http/fail 404 "hide, show or erase."))))

(defn- offer-partner
  "Offers to partner with a site, or accepts its offer, and tells it."
  [request env ^js ctx url]
  (http/with-json request 1024
    (fn [{:keys [domain]}]
      (let [domain (text/domain-of domain)]
        (if (nil? domain)
          (http/fail 422 "domain is the partner's domain, like example.com.")
          (.then (js/Promise.all #js [(stub/execute env {:command/type :partner/offer :domain domain})
                                      (stub/ask env "partners" {})])
                 (fn [[answer {:keys [settings]}]]
                   (when-not (:error answer)
                     (.waitUntil ctx (partners/notify! env domain (partners/own-domain settings url))))
                   (decided answer))))))))

(defn- partner-action
  [env ^js ctx url domain action]
  (let [domain (text/domain-of domain)]
    (if (nil? domain)
      (js/Promise.resolve (http/fail 422 "That is no domain."))
      (case action
        "decline" (run env {:command/type :partner/decline :domain domain})
        "remove" (.then (js/Promise.all #js [(stub/execute env {:command/type :partner/remove :domain domain})
                                             (stub/ask env "partners" {})])
                        (fn [[answer {:keys [settings]}]]
                          (.waitUntil ctx (partners/notify! env domain (partners/own-domain settings url)))
                          (decided answer)))
        (js/Promise.resolve (http/fail 404 "decline or remove."))))))

(defn- dispatch
  [^js request ^js env ^js ctx ^js url segments]
  (let [method (.-method request)]
    (case [method (first segments)]
      ["GET" "overview"] (overview env url)
      ["POST" "settings"] (settings request env)
      ["PUT" "files"] (put-file request env url)
      ["POST" "uploads"] (cond
                           (= 1 (count segments)) (start-upload request env)
                           (= "complete" (second segments)) (complete-upload request env)
                           :else (http/fail 404 "There is no such address."))
      ["PUT" "uploads"] (put-part request env url)
      ["GET" "pieces"] (let [piece-id (second segments)]
                         (if (text/id? piece-id)
                           (.then (stub/ask env "known" {:piece-id piece-id})
                                  (fn [{:keys [known]}] (http/json 200 {:id piece-id :known known})))
                           (http/fail 404 "There is no such address.")))
      ["POST" "pieces"] (if (= 1 (count segments)) (publish request env url) (change-piece request env (second segments)))
      ["DELETE" "pieces"] (remove-piece env ctx (second segments))
      ["GET" "comments"] (.then (stub/ask env "adminComments" {}) (fn [rows] (http/json 200 {:comments rows})))
      ["POST" "comments"] (comment-action env (second segments) (get segments 2))
      ["POST" "partners"] (if (= 1 (count segments))
                            (offer-partner request env ctx url)
                            (partner-action env ctx url (second segments) (get segments 2)))
      (http/fail 404 "There is no such address."))))

(def ^:private publisher-may
  "What a publisher may do besides their own passkeys: videos and
   comments."
  #{["GET" "overview"] ["PUT" "files"] ["POST" "uploads"] ["PUT" "uploads"] ["GET" "pieces"]
    ["POST" "pieces"] ["DELETE" "pieces"] ["GET" "comments"] ["POST" "comments"]})

(defn route
  "The admin API: the passkey steps without login, the rest for a
   logged-in member or the agent, by role."
  [^js request ^js env ^js ctx ^js url segments]
  (if (= "auth" (first segments))
    (auth/route request env url (vec (rest segments)))
    (.then (auth/who request env)
           (fn [caller]
             (let [area (first segments)]
               (cond
                 (nil? caller) (http/fail 401 "Log in with your passkey first.")
                 (contains? #{"me" "team"} area) (team/route request env url segments caller)
                 (or (= "owner" (get-in caller [:member :role]))
                     (contains? publisher-may [(.-method request) area]))
                 (dispatch request env ctx url segments)
                 :else (http/fail 403 "Only an owner of the site can do that.")))))))
