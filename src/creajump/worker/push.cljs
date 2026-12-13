(ns creajump.worker.push
  "Notifications of new pieces to the browsers that follow the site.
   Each browser names an address at its maker's push service (Google,
   Mozilla, Apple, Microsoft); the site sends one message there per
   follower, encrypted for that browser alone (`creajump.push`), signed
   with the site's key VAPID_PRIVATE_KEY. No push provider, no cost.

   The site's Durable Object sends them from its alarm
   (`creajump.worker.site`), a batch at a time."
  (:require [clojure.string :as str]
            [creajump.push :as push]
            [creajump.worker.http :as http]))

(def push-hosts
  "The push services a browser may name. Only these get a request: an
   address made up to have the site send elsewhere is refused."
  [#"fcm\.googleapis\.com"
   #"updates\.push\.services\.mozilla\.com"
   #"(?:[a-z0-9-]+\.)*push\.apple\.com"
   #"(?:[a-z0-9-]+\.)*notify\.windows\.com"])

(defn- push-host?
  [host]
  (boolean (some #(re-matches % host) push-hosts)))

(defn subscription
  "A browser's subscription as its page sent it (PushSubscription's
   toJSON), checked: {:endpoint :p256dh :auth}, or nil."
  [{:keys [endpoint keys]}]
  (let [^js url (when (and (string? endpoint) (<= (count endpoint) 1024))
                  (try (js/URL. endpoint) (catch :default _ nil)))
        {:keys [p256dh auth]} keys]
    (when (and url
               (= "https:" (.-protocol url))
               (str/blank? (.-port url))
               (push-host? (.-hostname url))
               (= 65 (some-> (push/decode64 p256dh) .-length))
               (= 16 (some-> (push/decode64 auth) .-length)))
      {:endpoint endpoint :p256dh p256dh :auth auth})))

(defn site-key
  "The site's key, nil when VAPID_PRIVATE_KEY is not set or no key."
  [env]
  (push/vapid-key (http/secret env "VAPID_PRIVATE_KEY")))

(def ttl
  "How long a push service keeps a message for a browser that is off,
   in seconds: two days. A new piece is old news after that."
  (* 2 24 60 60))

(defn audience
  "The origin of a push service's address: whom its header is for."
  [endpoint]
  (.-origin (js/URL. endpoint)))

(defn authorizations
  "A promise of the signed header for each push service the followers
   use, by its origin: one signature per service and batch."
  [key followers subject now]
  (let [audiences (vec (distinct (map (comp audience :endpoint) followers)))]
    (.then (js/Promise.all (clj->js (map #(push/authorization key % subject now) audiences)))
           (fn [headers] (zipmap audiences headers)))))

(defn- outcome
  [^js response endpoint]
  (let [status (.-status response)]
    (some-> (.-body response) (.cancel))
    (cond
      (<= 200 status 299) :sent
      ;; the browser unsubscribed or the address expired: forget it
      (#{404 410} status) :gone
      :else (do (js/console.warn "push refused" status (.-hostname (js/URL. endpoint)))
                :failed))))

(defn send!
  "A promise of what became of `message` (bytes) to one follower: :sent,
   :gone (the browser no longer takes them) or :failed."
  [follower message authorization]
  (-> (push/encrypt {:payload message :p256dh (:p256dh follower) :auth (:auth follower)})
      (.then (fn [body]
               (js/fetch (:endpoint follower)
                         #js {:method "POST"
                              :headers #js {"ttl" (str ttl)
                                            "content-encoding" "aes128gcm"
                                            "content-type" "application/octet-stream"
                                            "urgency" "normal"
                                            ;; a newer piece replaces one still waiting
                                            "topic" "new-video"
                                            "authorization" authorization}
                              :body body})))
      (.then #(outcome % (:endpoint follower)))
      (.catch (fn [^js e]
                (js/console.warn "push not sent" (.-message e))
                :failed))))

(def caption-length
  "How much of a caption a notification shows."
  140)

(def words
  {"en" "New video" "de" "Neues Video"})

(defn message
  "The notification of `piece` as the service worker (public/sw.js)
   shows it, JSON as bytes: who, what, where it opens."
  [{:keys [settings piece origin icon]}]
  (let [caption (str/trim (or (:caption piece) ""))
        title (if (str/blank? (:name settings)) (or (:domain settings) (.-host (js/URL. origin))) (:name settings))]
    (.encode (js/TextEncoder.)
             (js/JSON.stringify
              (clj->js (cond-> {:title title
                                :body (if (str/blank? caption)
                                        (get words (:language settings) (get words "en"))
                                        (if (> (count caption) caption-length)
                                          (str (subs caption 0 (dec caption-length)) "…")
                                          caption))
                                :url (str origin "/p/" (:id piece))}
                         icon (assoc :icon icon)))))))
