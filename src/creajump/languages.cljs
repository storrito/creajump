(ns creajump.languages
  "The languages creajump's pages speak: the 20 most spoken in the world
   (Ethnologue 2026, speakers in all, Egyptian Arabic written as Arabic).
   Used by the Worker (the site's language setting, the notification
   title) and by the pages (which language a visitor gets)."
  (:require [clojure.string :as str]))

(def languages
  "Code, the language's name in itself, `:html` when the page's lang
   attribute differs from the code, `:rtl?` for right to left, and the
   title of a new video's notification."
  [{:code "en" :name "English" :new-video "New video"}
   {:code "zh" :name "中文" :html "zh-Hans" :new-video "新视频"}
   {:code "hi" :name "हिन्दी" :new-video "नया वीडियो"}
   {:code "es" :name "Español" :new-video "Nuevo vídeo"}
   {:code "ar" :name "العربية" :rtl? true :new-video "فيديو جديد"}
   {:code "fr" :name "Français" :new-video "Nouvelle vidéo"}
   {:code "bn" :name "বাংলা" :new-video "নতুন ভিডিও"}
   {:code "pt" :name "Português" :new-video "Novo vídeo"}
   {:code "id" :name "Bahasa Indonesia" :new-video "Video baru"}
   {:code "ur" :name "اردو" :rtl? true :new-video "نئی ویڈیو"}
   {:code "ru" :name "Русский" :new-video "Новое видео"}
   {:code "de" :name "Deutsch" :new-video "Neues Video"}
   {:code "ja" :name "日本語" :new-video "新しい動画"}
   {:code "pcm" :name "Naijá" :new-video "New video don land"}
   {:code "mr" :name "मराठी" :new-video "नवीन व्हिडिओ"}
   {:code "vi" :name "Tiếng Việt" :new-video "Video mới"}
   {:code "te" :name "తెలుగు" :new-video "కొత్త వీడియో"}
   {:code "sw" :name "Kiswahili" :new-video "Video mpya"}
   {:code "ha" :name "Hausa" :new-video "Sabon bidiyo"}
   {:code "tr" :name "Türkçe" :new-video "Yeni video"}])

(def by-code
  (into {} (map (juxt :code identity)) languages))

(def codes
  (set (keys by-code)))

(defn- tag-code
  "Our code for a browser's language tag such as \"pt-BR\", or nil.
   Chinese in traditional characters has no code yet: such a tag is
   skipped rather than answered in simplified characters."
  [tag]
  (let [tag (str/lower-case (or tag ""))
        base (first (str/split tag #"[-_]"))]
    (when-not (and (= "zh" base) (re-find #"hant|-tw|-hk|-mo" tag))
      (when (contains? codes base) base))))

(defn browser-code
  "The first of the browser's languages (`tags`, most wanted first) that
   the pages speak, or nil."
  [tags]
  (some tag-code tags))

(defn pick
  "The language a visitor gets: the first of their browser's that the
   pages speak, else the site's, else English."
  [tags site-language]
  (or (browser-code tags)
      (when (contains? codes site-language) site-language)
      "en"))

(defn html-lang
  [code]
  (let [{:keys [html]} (by-code code)] (or html code)))

(defn rtl?
  [code]
  (boolean (:rtl? (by-code code))))

(defn new-video
  "The title of a new video's notification in the site's language."
  [code]
  (:new-video (by-code code) "New video"))
