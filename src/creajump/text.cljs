(ns creajump.text
  "Checks of the small pieces of text that come in from outside: ids,
   domains, media keys, names, email addresses. Shared by the domain,
   the Worker and the pages."
  (:require [clojure.string :as str]))

(def caption-limit 2200)
(def name-limit 40)
(def comment-limit 500)
(def email-limit 254)

(defn id?
  "An id the site made: letters, digits and dashes, 8 to 64 long."
  [s]
  (and (string? s) (boolean (re-matches #"[A-Za-z0-9-]{8,64}" s))))

(defn media-key?
  "A key of the site's bucket, as an upload answered it: media/ and a
   file name without a way out of the folder."
  [s]
  (and (string? s)
       (boolean (re-matches #"media/[A-Za-z0-9-]{8,64}\.[a-z0-9]{2,5}" s))))

(defn domain?
  "A host name like example.com or tv.example.com, lowercase, no port,
   no scheme. localhost and a dotless name are not partners."
  [s]
  (and (string? s)
       (<= (count s) 253)
       (boolean (re-matches #"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]" s))))

(defn domain-of
  "The host of what a creator typed: https://Example.com/ is
   example.com. nil when it is no domain."
  [s]
  (when (string? s)
    (let [host (-> s str/trim str/lower-case
                   (str/replace #"^[a-z]+://" "")
                   (str/replace #"[/?#].*$" "")
                   (str/replace #":\d+$" "")
                   (str/replace #"\.$" ""))]
      (when (domain? host) host))))

(defn short-text?
  [s]
  (and (string? s) (not (str/blank? s)) (<= (count s) 80)))

(defn instant?
  "An ISO 8601 time with a date, like 2024-05-01T10:00:00Z."
  [s]
  (and (string? s)
       (boolean (re-matches #"\d{4}-\d{2}-\d{2}(T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})?)?" s))
       (not (js/isNaN (.getTime (js/Date. s))))))

(defn email?
  "Good enough to send a confirmation to: the mail that comes back is
   the real check."
  [s]
  (and (string? s)
       (<= (count s) email-limit)
       (boolean (re-matches #"[^\s@<>\"]+@[^\s@<>\"]+\.[^\s@<>\"]{2,}" s))))

(defn clean-name
  "A commenter's name: trimmed, inner whitespace folded, at most
   `name-limit` characters. nil when nothing is left."
  [s]
  (when (string? s)
    (let [cleaned (-> s (str/replace #"[\u0000-\u001f\u007f]" "") (str/replace #"\s+" " ") str/trim)]
      (when-not (str/blank? cleaned)
        (subs cleaned 0 (min name-limit (count cleaned)))))))

(defn clean-comment
  "A comment's text: trimmed, at most three empty lines in a row, nil
   when empty or too long."
  [s]
  (when (string? s)
    (let [cleaned (-> s
                      (str/replace #"\r\n?" "\n")
                      (str/replace #"[\u0000-\u0008\u000b-\u001f\u007f]" "")
                      (str/replace #"\n{4,}" "\n\n\n")
                      str/trim)]
      (when (and (not (str/blank? cleaned)) (<= (count cleaned) comment-limit))
        cleaned))))

(defn link?
  "Whether a text carries a link or an address that reads like one:
   such a comment waits for the creator, the usual way spam comes in."
  [s]
  (boolean (re-find #"(?i)(https?://|www\.|\b[a-z0-9-]+\.(com|net|org|io|ru|cn|xyz|top|info|biz|link|click|shop|site|online|app|me|ly|gg)\b)" s)))
