(ns creajump.worker.guard
  "What stands between a visitor's comment and the page: Turnstile,
   which tells people from bots, and a check of the text with Workers AI
   in the creator's own account (its free daily quota covers a small
   site). Plus a plain rule: a comment with a link waits for the
   creator, the way most spam comes in."
  (:require [clojure.string :as str]
            [creajump.text :as text]
            [creajump.worker.http :as http]))

(def siteverify "https://challenges.cloudflare.com/turnstile/v0/siteverify")

(defn human?
  "A promise of whether Turnstile vouches for the visitor's token. Not
   set up (no TURNSTILE_SECRET) or not reachable: nil, which the caller
   treats as unchecked."
  [^js env token ip]
  (if-some [secret (http/secret env "TURNSTILE_SECRET")]
    (if-not (and (string? token) (< 0 (count token) 2049))
      (js/Promise.resolve false)
      (-> (js/fetch siteverify #js {:method "POST"
                                    :headers #js {"content-type" "application/json"}
                                    :body (js/JSON.stringify (clj->js (cond-> {:secret secret :response token}
                                                                         ip (assoc :remoteip ip))))})
          (.then (fn [^js response] (.json response)))
          (.then (fn [^js answer] (true? (.-success answer))))
          (.catch (fn [_] nil))))
    (js/Promise.resolve nil)))

(def model
  "Llama Guard: answers whether a text is safe and, if not, which of
   its hazard categories it falls into."
  "@cf/meta/llama-guard-3-8b")

(defn verdict
  "What Llama Guard answered, as :safe, :unsafe or nil when it cannot be
   read. Its answer comes as an object with `safe`, or as text that
   starts with safe or unsafe."
  [^js answer]
  (let [^js response (when answer (.-response answer))]
    (cond
      (and response (boolean? (.-safe response))) (if (.-safe response) :safe :unsafe)
      (string? response) (let [t (str/lower-case (str/trim response))]
                           (cond (str/starts-with? t "unsafe") :unsafe
                                 (str/starts-with? t "safe") :safe))
      :else nil)))

(defn checked
  "A promise of the fate of a comment: `{:status \"visible\"}`, or held
   or hidden with the reason. A link holds it; without Turnstile's word
   or without the AI check it is held for the creator; the AI's unsafe
   hides it. `MODERATION=off` (tests and local runs only) skips
   Turnstile and the AI."
  [^js env body human]
  (cond
    (false? human) (js/Promise.resolve {:status "hidden" :reason "bot"})
    (text/link? body) (js/Promise.resolve {:status "held" :reason "link"})
    ;; local runs and tests: no Turnstile, no AI
    (= "off" (http/secret env "MODERATION")) (js/Promise.resolve {:status "visible"})
    (nil? human) (js/Promise.resolve {:status "held" :reason "unchecked"})
    (nil? (.-AI env)) (js/Promise.resolve {:status "held" :reason "unchecked"})
    :else
    (-> (.run (.-AI env) model (clj->js {:messages [{:role "user" :content body}]}))
        (.then (fn [answer]
                 (case (verdict answer)
                   :safe {:status "visible"}
                   :unsafe {:status "hidden" :reason "filter"}
                   {:status "held" :reason "unchecked"})))
        (.catch (fn [_] {:status "held" :reason "unchecked"})))))
