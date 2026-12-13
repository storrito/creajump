(ns creajump.client.net
  "The page's requests: to its own site and to partners' sites."
  (:require [clojure.string :as str]))

(defn- parse
  [^js response]
  (.then (.text response)
         (fn [text]
           (let [body (try (js->clj (js/JSON.parse text) :keywordize-keys true) (catch :default _ nil))]
             {:status (.-status response) :ok (.-ok response) :body body}))))

(defn get-json
  "A promise of {:status :ok :body}; a network failure is status 0."
  [url]
  (-> (js/fetch url #js {:headers #js {"accept" "application/json"}})
      (.then parse)
      (.catch (fn [_] {:status 0 :ok false}))))

(defn post-json
  [url body]
  (-> (js/fetch url #js {:method "POST"
                         :headers #js {"content-type" "application/json"}
                         :body (js/JSON.stringify (clj->js body))})
      (.then parse)
      (.catch (fn [_] {:status 0 :ok false}))))

(defn beacon!
  "Sends `body` to `url` as text/plain, which needs no preflight and
   survives the page being closed."
  [url body]
  (let [blob (js/Blob. #js [(js/JSON.stringify (clj->js body))] #js {:type "text/plain"})]
    (when-not (and (.-sendBeacon js/navigator) (.sendBeacon js/navigator url blob))
      (js/fetch url #js {:method "POST" :body blob :keepalive true :mode "no-cors"}))))

(defn site-url
  "The address of `path` on the site at `origin` (like
   https://example.com), or on this site when `origin` is nil."
  [origin path]
  (if origin (str origin path) path))

(defn stored
  "A value the page keeps in this browser, nil when there is none."
  [key]
  (try (some-> (.getItem js/localStorage key) js/JSON.parse (js->clj))
       (catch :default _ nil)))

(defn store!
  [key value]
  (try (.setItem js/localStorage key (js/JSON.stringify (clj->js value)))
       (catch :default _ nil)))

(defn param
  [name]
  (.get (js/URLSearchParams. (.-search js/location)) name))

(defn drop-params!
  "Takes `names` out of the address bar, keeping the rest."
  [names]
  (let [url (js/URL. (.-href js/location))]
    (doseq [n names] (.delete (.-searchParams url) n))
    (.replaceState js/history nil "" (str (.-pathname url) (let [s (str (.-search url))] (if (str/blank? s) "" s))))))
