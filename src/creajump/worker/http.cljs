(ns creajump.worker.http
  "Responses, and what a request carries, for the Worker's routes."
  (:require [clojure.string :as str]))

(defn- headers
  [m]
  (let [h (js/Headers.)]
    (doseq [[k v] m]
      (when (some? v)
        (.set h k (str v))))
    h))

(defn respond
  [status body header-map]
  (js/Response. body #js {:status status :headers (headers header-map)}))

(defn json
  "`value`, Clojure data, as a JSON response. Not stored by any cache
   unless `more` says so."
  ([status value] (json status value nil))
  ([status value more]
   (respond status (str (js/JSON.stringify (clj->js value)) "\n")
            (merge {"content-type" "application/json; charset=utf-8" "cache-control" "no-store"} more))))

(def open
  "What a partner's page may read from any origin: the feed and the
   counts it reports. Nothing behind it needs a cookie."
  {"access-control-allow-origin" "*"})

(defn fail
  "A refusal: a status and one sentence that says what to do."
  ([status sentence] (fail status sentence nil))
  ([status sentence more]
   (json status {:error sentence} more)))

(defn redirect
  [location]
  (respond 303 nil {"location" location "cache-control" "no-store"}))

(defn preflight
  []
  (respond 204 nil {"access-control-allow-origin" "*"
                    "access-control-allow-methods" "GET, POST, OPTIONS"
                    "access-control-allow-headers" "content-type"
                    "access-control-max-age" "86400"}))

(defn bearer
  "The token of an `Authorization: Bearer` header, or nil."
  [^js request]
  (when-some [value (.get (.-headers request) "authorization")]
    (second (re-matches #"(?i)bearer\s+(\S+)" value))))

(defn client-ip
  [^js request]
  (.get (.-headers request) "cf-connecting-ip"))

(defn read-text
  "A promise of the request's body as text, or of nil when it is longer
   than `limit` bytes. The body is counted while it comes in and given
   up past the limit, so a sender cannot fill the Worker's memory."
  [^js request limit]
  (let [declared (js/Number (or (.get (.-headers request) "content-length") "0"))
        ^js body (.-body request)]
    (cond
      (< limit declared) (js/Promise.resolve nil)
      (nil? body) (js/Promise.resolve "")
      :else
      (let [^js reader (.getReader body)
            decoder (js/TextDecoder.)]
        (letfn [(step [text size]
                  (.then (.read reader)
                         (fn [^js result]
                           (if (.-done result)
                             (str text (.decode decoder))
                             (let [^js chunk (.-value result)
                                   size (+ size (.-byteLength chunk))]
                               (if (< limit size)
                                 (.then (.cancel reader) (fn [_] nil))
                                 (step (str text (.decode decoder chunk #js {:stream true})) size)))))))]
          (step "" 0))))))

(defn read-json
  "A promise of the request's JSON body as Clojure data with keyword
   keys, `::too-long` past `limit` bytes, `::bad` when it is no JSON
   object."
  [request limit]
  (.then (read-text request limit)
         (fn [text]
           (cond
             (nil? text) ::too-long
             (str/blank? text) {}
             :else (let [parsed (try (js/JSON.parse text) (catch :default _ ::bad))]
                     (if (and (not= ::bad parsed) (some? parsed) (= "object" (goog/typeOf parsed)))
                       (js->clj parsed :keywordize-keys true)
                       ::bad))))))

(defn with-json
  "A promise of `(f body)` for a JSON object body of at most `limit`
   bytes, else of the refusal."
  [request limit f]
  (.then (read-json request limit)
         (fn [body]
           (case body
             ::too-long (fail 413 (str "The body is longer than " limit " bytes."))
             ::bad (fail 400 "The body is one JSON object.")
             (f body)))))

(defn same?
  "Whether two secrets are the same text, compared without telling by
   the time it takes where they differ."
  [a b]
  (if (and (string? a) (string? b) (seq a) (seq b))
    (let [encode #(.encode (js/TextEncoder.) %)]
      (-> (js/Promise.all #js [(.digest js/crypto.subtle "SHA-256" (encode a))
                               (.digest js/crypto.subtle "SHA-256" (encode b))])
          (.then (fn [^js digests]
                   (let [x (js/Uint8Array. (aget digests 0))
                         y (js/Uint8Array. (aget digests 1))]
                     (zero? (reduce bit-or 0 (map bit-xor (array-seq x) (array-seq y)))))))))
    (js/Promise.resolve false)))

(def ^:private id-alphabet
  "Letters and digits that are not mistaken for each other."
  "abcdefghjkmnpqrstuvwxyz23456789")

(defn random-id
  "A random id of `n` characters."
  [n]
  (let [bytes (js/crypto.getRandomValues (js/Uint8Array. n))]
    (apply str (map #(nth id-alphabet (mod % (count id-alphabet))) (array-seq bytes)))))

(defn secret
  "A secret or variable of the Worker, nil when it is not set."
  [^js env name]
  (let [value (aget env name)]
    (when (and (string? value) (seq value)) value)))
