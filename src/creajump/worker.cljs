(ns creajump.worker
  "A creator's site as a Cloudflare Worker. The pages and their scripts
   are static assets, served without the Worker (free). The Worker runs
   for the paths wrangler.jsonc lists in `run_worker_first`:

     GET  /api/feed[?after=<piece>]     the site and a page of pieces; any origin may read it
     GET  /api/pieces/<id>/comments     the visible comments of a piece
     POST /api/pieces/<id>/comments     a visitor's comment: name, body, turnstile
     POST /api/comments/<id>/report     a visitor reports a comment
     POST /api/visits                   counts of a visit: likes, views, via, from
     POST /api/follow                   a browser follows: its push subscription
     POST /api/unfollow                 a browser stops following: its endpoint
     POST /api/partners/notify          another site says: read my card again
     GET  /.well-known/creajump.json    the site's card, for partners
     GET  /media/<key>                  a file, when there is no MEDIA_ORIGIN
     GET  /p/<id>                       the page, opened at one piece, with its preview tags
     GET  /manifest.webmanifest         the site as a home screen app
     GET  /apple-touch-icon.png         the home screen icon on an iPhone
     /admin/api/…                       the creator's team, with a passkey login (`creajump.worker.admin`)
     /admin.webmanifest                 the admin page as an app on a home screen

   The site's data is one Durable Object (`creajump.worker.site`)."
  (:require [clojure.string :as str]
            [creajump.text :as text]
            [creajump.worker.admin :as admin]
            [creajump.worker.guard :as guard]
            [creajump.worker.http :as http]
            [creajump.worker.media :as media]
            [creajump.worker.partners :as partners]
            [creajump.worker.push :as push]
            [creajump.worker.site]
            [creajump.worker.stub :as stub]))

(def feed-max-age
  "How long the edge keeps the feed, in seconds: a new piece shows up
   this late, and a busy site's visitors share one read of the Object."
  30)

(defn- piece-for-visitors
  [env piece]
  (-> piece
      (update :video (fn [video] (-> video (select-keys [:type :width :height :duration]) (assoc :url (media/url env (:key video))))))
      (assoc :poster (media/url env (:poster piece)))
      (dissoc :source)))

(defn- feed-body
  [env {:keys [settings pieces partners]} domain]
  {:site (-> (select-keys settings [:name :handle :bio :language :jump-after :comments-open :accent])
             (assoc :domain domain
                    :avatar (media/url env (:avatar settings))
                    :turnstile (http/secret env "TURNSTILE_SITE_KEY")
                    ;; the key a browser follows with; without it, nobody can
                    :push (:public (push/site-key env))))
   :pieces (mapv #(piece-for-visitors env %) pieces)
   :partners (mapv #(assoc % :origin (partners/origin env (:domain %))) partners)})

(defn- absolute
  "A media URL as an absolute one: a partner's page plays it from
   elsewhere."
  [^js url u]
  (if (and u (str/starts-with? u "/")) (str (.-origin url) u) u))

(defn- absolute-feed
  [url body]
  (-> body
      (update-in [:site :avatar] #(absolute url %))
      (update :pieces (fn [pieces]
                        (mapv (fn [piece]
                                (-> piece
                                    (update-in [:video :url] #(absolute url %))
                                    (update :poster #(absolute url %))))
                              pieces)))))

(defn- with-max-age
  "A feed from the cache with its own max-age again: on a cache hit
   Cloudflare puts in the zone's Browser Cache TTL (4 hours unless the
   creator changed it), and a returning visitor would then miss new
   videos for that long."
  [^js cached]
  (let [response (js/Response. (.-body cached) cached)]
    (.set (.-headers response) "cache-control" (str "public, max-age=" feed-max-age))
    response))

(defn- feed
  [^js request ^js env ^js ctx ^js url]
  (let [^js cache (.-default js/caches)
        key (js/Request. (.-href url))]
    (.then (.match cache key)
           (fn [cached]
             (if cached
               (with-max-age cached)
               (.then (stub/ask env "feed" {:after (.get (.-searchParams url) "after")})
                      (fn [answer]
                        (let [domain (partners/own-domain (:settings answer) url)
                              response (http/json 200 (absolute-feed url (feed-body env answer domain))
                                                  (merge http/open {"cache-control" (str "public, max-age=" feed-max-age)}))]
                          (.waitUntil ctx (.put cache key (.clone response)))
                          response))))))))

(def comment-body-limit 4096)

(defn- add-comment
  [^js request ^js env piece-id]
  (http/with-json
    request comment-body-limit
    (fn [{:keys [name body turnstile]}]
      (let [cleaned-name (text/clean-name name)
            cleaned-body (text/clean-comment body)]
        (cond
          (nil? cleaned-name) (http/fail 422 (str "A comment needs a name, at most " text/name-limit " characters."))
          (nil? cleaned-body) (http/fail 422 (str "A comment is text of at most " text/comment-limit " characters."))
          :else
          (.then (stub/ask env "piece" {:piece-id piece-id})
                 (fn [{:keys [piece settings]}]
                   (cond
                     (nil? piece) (http/fail 404 "There is no such piece.")
                     (not (:comments-open settings)) (http/fail 403 "Comments are closed on this site.")
                     :else
                     (-> (guard/human? env turnstile (http/client-ip request))
                         (.then #(guard/checked env cleaned-body %))
                         (.then (fn [{:keys [status reason]}]
                                  (stub/ask env "addComment" {:piece-id piece-id :name cleaned-name :body cleaned-body
                                                              :status status :reason reason})))
                         (.then (fn [answer]
                                  (if (:error answer)
                                    (http/fail 422 (:error answer))
                                    (http/json 201 (select-keys (:comment answer) [:id :name :body :status :at]))))))))))))))

(defn- comments
  [^js env piece-id]
  (.then (stub/ask env "comments" {:piece-id piece-id})
         (fn [rows] (http/json 200 {:comments (mapv #(select-keys % [:id :name :body :at]) rows)}))))

(defn- report
  [^js env comment-id]
  (.then (stub/execute env {:command/type :comment/report :comment/id comment-id})
         (fn [answer]
           (if (:error answer)
             (http/fail 404 (:error answer))
             (http/json 200 {:reported true})))))

(def visit-limit 16384)

(defn- tally
  "A count map from a visit's report, piece id or domain to a whole
   number, as plain strings."
  [m]
  (when (map? m)
    (into {} (keep (fn [[k n]] (when (and (int? n) (pos? n)) [(name k) n]))) (take 200 m))))

(defn- visits
  "One report a page sends: likes and views of this site's pieces, the
   partner site they were seen on (`via`), and the partner a visitor
   came from (`from`). Read as text: a beacon is sent as text/plain,
   which needs no preflight."
  [^js request ^js env]
  (.then (http/read-text request visit-limit)
         (fn [body]
           (let [parsed (try (js->clj (js/JSON.parse body) :keywordize-keys true) (catch :default _ nil))]
             (if-not (map? parsed)
               (http/fail 400 "The body is one JSON object." http/open)
               (let [{:keys [likes views via from]} parsed
                     views (tally views)
                     via (text/domain-of via)
                     from (text/domain-of from)
                     received (cond-> {}
                                via (assoc via (min 200 (reduce + 0 (vals views))))
                                from (update from (fnil + 0) 1))]
                 (.then (stub/ask env "count" {:likes (tally likes) :views views :received received})
                        (fn [_] (http/json 200 {:counted true} http/open)))))))))

(defn- follow
  "A browser follows: the subscription its page got from the browser.
   `replaces` is its address before the browser renewed it."
  [^js request ^js env]
  (http/with-json
    request 4096
    (fn [{:keys [subscription replaces]}]
      (if-some [checked (push/subscription subscription)]
        (if (push/site-key env)
          (.then (stub/ask env "follow" {:subscription checked :replaces replaces :now (js/Date.now)})
                 (fn [answer] (http/json 200 answer)))
          (http/fail 503 "Following is not set up on this site yet."))
        (http/fail 422 "subscription is the browser's push subscription: endpoint and keys (p256dh, auth).")))))

(defn- unfollow
  [^js request ^js env]
  (http/with-json
    request 2048
    (fn [{:keys [endpoint]}]
      (if (string? endpoint)
        (.then (stub/ask env "unfollow" {:endpoint endpoint})
               (fn [answer] (http/json 200 answer)))
        (http/fail 422 "endpoint is the address the browser followed with.")))))

(defn- png-avatar
  "The avatar's key when it is a PNG: the admin page makes it one, 512
   pixels square, which suits a home screen."
  [settings]
  (let [avatar (:avatar settings)]
    (when (and avatar (str/ends-with? avatar ".png")) avatar)))

(defn- manifest
  "The site as an app on a home screen: on an iPhone the way to get
   notifications at all. With `admin?`, the admin page as its own app,
   for the creator's team."
  [^js env ^js url admin?]
  (.then (stub/ask env "settings" {})
         (fn [{:keys [settings]}]
           (let [title (cond-> (if (str/blank? (:name settings)) (.-hostname url) (:name settings))
                         admin? (str " · admin"))
                 icon (some->> (png-avatar settings) (media/url env) (absolute url))]
             (http/respond 200
                           (js/JSON.stringify
                            (clj->js {:id (if admin? "/admin" "/")
                                      :name title
                                      :short_name (if (> (count title) 12) (str (subs title 0 11) "…") title)
                                      :lang (:language settings)
                                      :start_url (if admin? "/admin" "/")
                                      :scope (if admin? "/admin" "/")
                                      :display "standalone"
                                      :background_color "#000000"
                                      :theme_color "#000000"
                                      :icons (if icon
                                               [{:src icon :sizes "512x512" :type "image/png" :purpose "any"}]
                                               [{:src "/favicon.svg" :sizes "any" :type "image/svg+xml"}])}))
                           {"content-type" "application/manifest+json"
                            "cache-control" "public, max-age=300"})))))

(defn- touch-icon
  [^js request ^js env]
  (.then (stub/ask env "settings" {})
         (fn [{:keys [settings]}]
           (if-some [key (png-avatar settings)]
             (media/serve (.-MEDIA env) key request)
             (http/fail 404 "This site has no PNG picture.")))))

(defn- card
  [^js env ^js url]
  (.then (stub/ask env "partners" {})
         (fn [{:keys [settings partners]}]
           (let [domain (partners/own-domain settings url)]
             (http/json 200 (partners/well-known env settings partners domain)
                        (merge http/open {"cache-control" "public, max-age=60"}))))))

(defn receive-notice
  "Another site asks to be read again: an offer when it lists us, the
   end of the connection when it no longer does."
  [^js request ^js env ^js url]
  (http/with-json
    request 1024
    (fn [{:keys [from]}]
      (if-some [domain (text/domain-of from)]
        (.then (js/Promise.all #js [(partners/read-card env domain) (stub/ask env "partners" {})])
               (fn [[card {:keys [settings partners]}]]
                 (let [own (partners/own-domain settings url)
                       known (some #(when (= domain (:domain %)) %) partners)]
                   (cond
                     (nil? card) (http/fail 422 "Your card at /.well-known/creajump.json could not be read.")
                     (partners/lists? card own)
                     (.then (stub/execute env (cond-> {:command/type :partner/receive-offer :domain domain}
                                                (partners/name-of card) (assoc :name (partners/name-of card))))
                            (fn [answer] (if (:error answer) (http/fail 422 (:error answer)) (http/json 200 {:noted true}))))
                     (and known (not= "offered" (:state known)))
                     (.then (stub/execute env {:command/type :partner/remove :domain domain})
                            (fn [_] (http/json 200 {:noted true})))
                     :else (http/json 200 {:noted false})))))
        (http/fail 422 "from is your site's domain.")))))

(defn- escape-attr
  [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "\"" "&quot;") (str/replace "<" "&lt;")))

(defn- piece-page
  "The page for a link to one piece: the static page with the preview
   tags a messenger or a social network shows."
  [^js request ^js env ^js url piece-id]
  (.then (js/Promise.all #js [(.fetch (.-ASSETS env) (js/Request. (str (.-origin url) "/") request))
                              (stub/ask env "piece" {:piece-id piece-id})])
         (fn [[^js page {:keys [piece settings]}]]
           (if (nil? piece)
             page
             (let [title (let [n (:name settings)] (if (str/blank? n) (.-hostname url) n))
                   description (let [c (:caption piece)] (subs c 0 (min 200 (count c))))
                   poster (absolute url (media/url env (:poster piece)))
                   video (absolute url (media/url env (get-in piece [:video :key])))
                   tags (str "<meta property=\"og:type\" content=\"video.other\">"
                             "<meta property=\"og:title\" content=\"" (escape-attr title) "\">"
                             "<meta property=\"og:description\" content=\"" (escape-attr description) "\">"
                             "<meta property=\"og:url\" content=\"" (escape-attr (.-href url)) "\">"
                             (when poster (str "<meta property=\"og:image\" content=\"" (escape-attr poster) "\">"))
                             "<meta property=\"og:video\" content=\"" (escape-attr video) "\">"
                             "<meta name=\"twitter:card\" content=\"summary_large_image\">")]
               (-> (js/HTMLRewriter.)
                   (.on "head" #js {:element (fn [^js el] (.append el tags #js {:html true}))})
                   (.transform page)))))))

(defn- route
  [^js request ^js env ^js ctx]
  (let [url (js/URL. (.-url request))
        path (.-pathname url)
        method (.-method request)
        segments (vec (rest (str/split path #"/")))]
    (cond
      (= "OPTIONS" method) (http/preflight)

      (str/starts-with? path "/admin/api/") (admin/route request env ctx url (vec (drop 2 segments)))

      (and (= "GET" method) (= "/api/feed" path)) (feed request env ctx url)

      (and (= ["api" "pieces"] (subvec segments 0 (min 2 (count segments)))) (= 4 (count segments)) (= "comments" (nth segments 3)))
      (case method
        "GET" (comments env (nth segments 2))
        "POST" (add-comment request env (nth segments 2))
        (http/fail 405 "GET or POST."))

      (and (= "POST" method) (= 4 (count segments)) (= ["api" "comments"] (subvec segments 0 2)) (= "report" (nth segments 3)))
      (report env (nth segments 2))

      (and (= "POST" method) (= "/api/visits" path)) (visits request env)
      (and (= "POST" method) (= "/api/follow" path)) (follow request env)
      (and (= "POST" method) (= "/api/unfollow" path)) (unfollow request env)
      (and (= "GET" method) (= "/manifest.webmanifest" path)) (manifest env url false)
      (and (= "GET" method) (= "/admin.webmanifest" path)) (manifest env url true)
      (and (= "GET" method) (= "/apple-touch-icon.png" path)) (touch-icon request env)
      (and (= "POST" method) (= "/api/partners/notify" path)) (receive-notice request env url)
      (and (= "GET" method) (= "/.well-known/creajump.json" path)) (card env url)

      (and (= "GET" method) (= "media" (first segments)) (= 2 (count segments)))
      (media/serve (.-MEDIA env) (str "media/" (second segments)) request)

      (and (= "GET" method) (= "p" (first segments)) (= 2 (count segments)))
      (piece-page request env url (second segments))

      (str/starts-with? path "/api/") (http/fail 404 "There is no such address.")

      :else (.fetch (.-ASSETS env) request))))

(def handler
  #js {:fetch (fn [request env ctx]
                (-> (js/Promise.resolve nil)
                    (.then (fn [_] (route request env ctx)))
                    (.catch (fn [^js e]
                              (js/console.error "request failed" (.-stack e))
                              (http/fail 500 "Something went wrong on this site. Try again later.")))))})
