(ns creajump.i18n-test
  (:require ["node:fs" :as fs]
            [cljs.test :refer [deftest is testing]]
            [clojure.string :as str]
            [creajump.i18n :as i18n]
            [creajump.i18n.en :as en]
            [creajump.languages :as languages]
            [replicant.string :as rs]))

(deftest alias-renders-words
  (let [de (i18n/prepare {"back-to" "Zurück zu {{:site}}" "post" "Senden"})]
    (is (= "<p>Zurück zu a.example · Senden · Share</p>"
           (rs/render [:p [i18n/k :back-to {:site "a.example"}] " · " [i18n/k :post] " · " [i18n/k :share]]
                      {:alias-data {:dictionary de}})))
    (testing "attribute values"
      (is (= "Zurück zu b.example" (i18n/t de :back-to {:site "b.example"})))
      (is (= "Visit b.example" (i18n/t de :visit {:site "b.example"}))))))

(deftest picks-the-visitors-language
  (is (= "pt" (languages/pick ["pt-BR" "en"] "de")))
  (is (= "de" (languages/pick ["xx"] "de")))
  (is (= "en" (languages/pick [] "xx")))
  (is (= "en" (languages/pick ["zh-TW"] nil)) "traditional Chinese is not answered in simplified")
  (is (= "zh" (languages/pick ["zh-CN"] nil)))
  (is (languages/rtl? "ar"))
  (is (= "zh-Hans" (languages/html-lang "zh"))))

(defn- placeholders [s]
  (set (re-seq #"\{\{[^}]+\}\}" (str s))))

(deftest every-language-has-the-words
  (doseq [{:keys [code]} languages/languages
          :when (not= "en" code)]
    (let [path (str "public/i18n/" code ".json")]
      (testing code
        (is (fs/existsSync path) (str path " is missing"))
        (when (fs/existsSync path)
          (let [words (update-keys (js->clj (js/JSON.parse (fs/readFileSync path "utf8"))) keyword)]
            (is (= #{} (set (remove (set (keys words)) (keys en/words)))) "keys missing")
            (is (= #{} (set (remove (set (keys en/words)) (keys words)))) "keys English does not have")
            (doseq [[k v] en/words]
              (is (= (placeholders v) (placeholders (get words k))) (str k " keeps its {{…}} as they are"))
              (is (not (str/blank? (get words k))) (str k " is empty")))))))))
