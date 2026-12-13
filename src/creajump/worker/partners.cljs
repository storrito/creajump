(ns creajump.worker.partners
  "How two sites become partners without a server in between.

   Every site publishes /.well-known/creajump.json: its name, its feed
   and the domains it offers to partner with or is connected to. A
   connection holds when both list each other. When a creator adds a
   partner, their Worker tells the other site (POST
   /api/partners/notify with its own domain); the other site does not
   believe the message, it reads the sender's file and acts on what it
   lists. The same message after a removal ends the connection on the
   other side, because the sender no longer lists it."
  (:require [creajump.text :as text]
            [creajump.worker.http :as http]
            [creajump.worker.media :as media]))

(def version 1)

(defn own-domain
  "The site's domain: the setting, else the host the request came to."
  [settings ^js url]
  (or (:domain settings) (.-hostname url)))

(defn- origins
  "Tests and local runs reach partners at other addresses:
   PARTNER_ORIGINS is JSON, domain to origin."
  [^js env]
  (when-some [text (http/secret env "PARTNER_ORIGINS")]
    (try (js->clj (js/JSON.parse text)) (catch :default _ nil))))

(defn origin
  "Where the site `domain` is reached."
  [env domain]
  (or (get (origins env) domain) (str "https://" domain)))

(defn well-known
  "The site's public card."
  [^js env settings partners domain]
  {:creajump version
   :domain domain
   :name (:name settings)
   :handle (:handle settings)
   :avatar (when-some [key (:avatar settings)]
             (let [u (media/url env key)]
               (if (re-find #"^https?://" u) u (str "https://" domain u))))
   :feed "/api/feed"
   :language (:language settings)
   :partners (vec (keep (fn [{:keys [domain state]}]
                          (when (#{"offered" "connected"} state) domain))
                        partners))})

(def card-limit 65536)

(defn read-card
  "A promise of the card of the site `domain`, or nil when it has none
   that can be read."
  [env domain]
  (-> (js/fetch (str (origin env domain) "/.well-known/creajump.json")
                #js {:headers #js {"accept" "application/json"} :redirect "follow"})
      (.then (fn [^js response]
               (if (.-ok response)
                 (.then (.text response)
                        (fn [body]
                          (when (<= (count body) card-limit)
                            (let [card (js->clj (js/JSON.parse body) :keywordize-keys true)]
                              (when (and (map? card) (= version (:creajump card)) (vector? (:partners card)))
                                card)))))
                 nil)))
      (.catch (fn [_] nil))))

(defn notify!
  "Tells `domain` to read our card again. A promise that never fails."
  [env domain own]
  (-> (js/fetch (str (origin env domain) "/api/partners/notify")
                #js {:method "POST"
                     :headers #js {"content-type" "application/json"}
                     :body (js/JSON.stringify #js {:from own})})
      (.then (fn [^js response] (.-ok response)))
      (.catch (fn [_] false))))

(defn lists?
  [card domain]
  (boolean (some #{domain} (:partners card))))

(defn name-of
  [card]
  (let [n (:name card)]
    (when (text/short-text? n) n)))
