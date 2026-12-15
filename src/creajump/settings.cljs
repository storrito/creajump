(ns creajump.settings
  "The settings of a site: what each one is, its default, how it is
   checked and how it is stored as text in the read model."
  (:require [clojure.string :as str]
            [creajump.languages :as languages]
            [creajump.text :as text]))

(def spec
  "Each setting: its kind and default. `jump-after` is how many of the
   creator's pieces a visitor sees before a partner's piece comes."
  {:name {:kind :text :default "" :limit 60}
   :handle {:kind :handle :default ""}
   :bio {:kind :text :default "" :limit 300}
   :avatar {:kind :media :default nil}
   :domain {:kind :domain :default nil}
   :language {:kind :language :default "en"}
   :accent {:kind :colour :default ""}
   :jump-after {:kind :count :default 6 :min 1 :max 50}
   :comments-open {:kind :boolean :default true}})

(defn- value-problem
  [k v]
  (let [{:keys [kind limit min max]} (get spec k)]
    (case kind
      :text (when-not (and (string? v) (<= (count v) limit))
              (str (name k) " is text of at most " limit " characters."))
      :handle (when-not (and (string? v) (re-matches #"[A-Za-z0-9_.]{0,30}" v))
                "handle is letters, digits, dots and underscores, at most 30, without the @.")
      :media (when-not (or (nil? v) (text/media-key? v))
               (str (name k) " is the key an upload answered with, or null."))
      :domain (when-not (text/domain? v)
                "domain is the site's own domain, like example.com.")
      :language (when-not (contains? languages/codes v)
                  (str "language is one of " (str/join ", " (sort languages/codes)) "."))
      :colour (when-not (and (string? v) (re-matches #"(?:#[0-9a-fA-F]{6})?" v))
                (str (name k) " is a colour like #ff3b1f, or empty for the default."))
      :count (when-not (and (int? v) (<= min v max))
               (str (name k) " is a whole number from " min " to " max "."))
      :boolean (when-not (boolean? v)
                 (str (name k) " is true or false."))
      nil)))

(defn problem
  "Why `settings` cannot be stored, or nil."
  [settings]
  (cond
    (not (map? settings)) "settings is an object of the settings to change."
    (empty? settings) "settings names at least one setting."
    :else (or (some (fn [k] (when-not (contains? spec k)
                              (str "There is no setting " (name k) ". There are: "
                                   (str/join ", " (map name (sort (keys spec)))) ".")))
                    (keys settings))
              (some (fn [[k v]] (value-problem k v)) settings))))

(defn encode
  "A setting as the text the read model stores."
  [k v]
  (case (get-in spec [k :kind])
    :count (str v)
    :boolean (if v "true" "false")
    (if (nil? v) "" (str v))))

(defn decode
  [k s]
  (case (get-in spec [k :kind])
    :count (let [n (js/parseInt s 10)] (if (js/isNaN n) (get-in spec [k :default]) n))
    :boolean (= "true" s)
    (:media :domain) (when-not (str/blank? s) s)
    s))

(defn defaults []
  (into {} (map (fn [[k {:keys [default]}]] [k default])) spec))

(defn decode-all
  "Rows of key and value as settings, defaults for the ones never set."
  [rows]
  (reduce (fn [settings {:keys [key value]}]
            (let [k (keyword key)]
              (if (contains? spec k)
                (assoc settings k (decode k value))
                settings)))
          (defaults)
          rows))
