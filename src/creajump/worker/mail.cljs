(ns creajump.worker.mail
  "The confirmation mail of a subscription, sent with Cloudflare's
   Email Service from the creator's own domain (the `EMAIL` binding and
   `MAIL_FROM`, an address of a domain onboarded with `wrangler email
   sending enable`). Sending to any address needs the Workers Paid
   plan.

   Cloudflare's Email Service is for transactional mail. A confirmation
   is one; mail to all subscribers about a new piece is a newsletter,
   which this project leaves to a newsletter service for now: the admin
   exports the confirmed addresses with their leave links."
  (:require [clojure.string :as str]
            [creajump.worker.http :as http]))

(def texts
  {"en" {:subject (fn [site] (str "Confirm: new videos from " site))
         :body (fn [site link]
                 (str "Hi,\n\nsomebody, hopefully you, asked to get an email when " site
                      " publishes a new video.\n\nConfirm here:\n" link
                      "\n\nIf it was not you, ignore this mail: without the confirmation nothing is stored for long and you get nothing else.\n"))
         :button "Confirm"}
   "de" {:subject (fn [site] (str "Bitte bestätigen: neue Videos von " site))
         :body (fn [site link]
                 (str "Hallo,\n\njemand, hoffentlich du, möchte eine E-Mail bekommen, wenn " site
                      " ein neues Video veröffentlicht.\n\nHier bestätigen:\n" link
                      "\n\nWarst du das nicht, ignoriere diese Mail: ohne Bestätigung bekommst du nichts weiter.\n"))
         :button "Bestätigen"}})

(defn- escape
  [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;") (str/replace "\"" "&quot;")))

(defn confirmation
  "The message for the binding's `send`."
  [{:keys [from to site link language]}]
  (let [{:keys [subject body button]} (get texts language (get texts "en"))
        plain (body site link)]
    {:from from
     :to to
     :subject (subject site)
     :text plain
     :html (str "<div style=\"font-family:system-ui,sans-serif;font-size:16px;line-height:1.5\">"
                (str/replace (escape (body site "")) "\n" "<br>")
                "<p><a href=\"" (escape link) "\" style=\"display:inline-block;padding:10px 18px;background:#111;color:#fff;border-radius:8px;text-decoration:none\">"
                (escape button) "</a></p></div>")}))

(defn ready?
  [^js env]
  (and (some? (.-EMAIL env)) (some? (http/secret env "MAIL_FROM"))))

(defn send!
  "A promise of true when the mail went out, false otherwise (logged)."
  [^js env message]
  (-> (.send (.-EMAIL env) (clj->js (assoc message :from (http/secret env "MAIL_FROM"))))
      (.then (fn [_] true))
      (.catch (fn [^js e]
                (js/console.error "mail not sent" (.-code e) (.-message e))
                false))))
