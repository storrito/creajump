(ns creajump.i18n
  "The pages' words in the visitor's language. Text goes into hiccup as
   `[i18n/k :key params]`, a Replicant alias looked up while rendering
   (https://replicant.fun/tutorials/i18n-alias/), with the dictionary
   passed as alias data. Attribute values, which an alias cannot fill,
   come from `t`. Dictionaries are m1p's: English in creajump.i18n.en,
   every other language in public/i18n/<code>.json, loaded when needed."
  (:require [clojure.string :as str]
            [creajump.i18n.en :as en]
            [creajump.languages :as languages]
            [m1p.core :as m1p]
            [replicant.alias :refer [defalias]]))

(defn- dictionary-value
  "A value with `{{:name}}` in it becomes m1p's interpolation."
  [v]
  (if (and (string? v) (str/includes? v "{{")) [:fn/str v] v))

(defn prepare
  "A dictionary ready for lookups from a language's words (a map with
   keyword keys, or the parsed JSON with string keys); English fills
   any key the language lacks."
  [words]
  (m1p/prepare-dictionary
   (update-vals (merge en/words (update-keys (or words {}) keyword)) dictionary-value)))

(def english (prepare nil))

(defn t
  "The word for `k` in `dictionary`, with `params` filled in."
  ([dictionary k] (t dictionary k nil))
  ([dictionary k params]
   (let [v (m1p/lookup {} (or dictionary english) k params)]
     (if (string? v) v (name k)))))

(defalias k
  [attrs [key params]]
  (t (-> attrs :replicant/alias-data :dictionary) key params))

(defn words-url
  "Where a language's words are, or nil for English, which is built in."
  [code]
  (when (and code (not= "en" code))
    (str "/i18n/" code ".json")))

(defn fetch-words
  "A promise of a language's words, nil for English (built in) or when
   they cannot be read: English then."
  [code]
  (if-let [url (words-url code)]
    (-> (js/fetch url)
        (.then (fn [^js response] (when (.-ok response) (.json response))))
        (.then (fn [json] (some-> json js->clj)))
        (.catch (fn [_] nil)))
    (js/Promise.resolve nil)))

(defn browser-languages
  "The browser's languages, most wanted first."
  []
  (if-let [tags (.-languages js/navigator)]
    (vec (array-seq tags))
    [(.-language js/navigator)]))

(defn use!
  "Makes `code` the page's language, with its `words` (nil: English):
   the lang and dir of the document; returns what goes into the state."
  [code words]
  (let [code (if (or words (= "en" code)) code "en")
        ^js root (.-documentElement js/document)]
    (set! (.-lang root) (languages/html-lang code))
    (set! (.-dir root) (if (languages/rtl? code) "rtl" "ltr"))
    {:language code :dictionary (prepare words)}))
