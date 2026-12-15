(ns creajump.site-test
  (:require [cljs.test :refer [deftest is testing]]
            [creajump.fake :as fake]
            [creajump.site :as site]
            [worker-event-sourcing.store :as store]))

(defn- fresh []
  (let [storage (fake/storage)]
    (store/schema! storage site/domain)
    storage))

(defn- execute! [storage command]
  (store/execute! storage site/domain command))

(def video {:key "media/abcdefgh12.mp4" :type "video/mp4" :width 1080 :height 1920 :duration 12.5 :bytes 1000})

(defn- publish! [storage id & {:as more}]
  (execute! storage (merge {:command/type :piece/publish :piece/id id :video video :caption "Hi"} more)))

(deftest settings
  (let [s (fresh)]
    (testing "defaults before anything is set"
      (is (= 6 (:jump-after (site/settings-of (.-sql s)))))
      (is (= "en" (:language (site/settings-of (.-sql s))))))
    (testing "a change is one event with only what changed"
      (is (= [{:jump-after 3 :name "Ana"}]
             (map :settings (:events (execute! s {:command/type :site/configure :settings {:jump-after 3 :name "Ana"}})))))
      (is (= [] (:events (execute! s {:command/type :site/configure :settings {:jump-after 3}}))))
      (is (= 3 (:jump-after (site/settings-of (.-sql s))))))
    (testing "a colour and a language other than English"
      (is (nil? (:error (execute! s {:command/type :site/configure :settings {:accent "#2b4bff" :language "ur"}}))))
      (is (= "#2b4bff" (:accent (site/settings-of (.-sql s)))))
      (is (= "ur" (:language (site/settings-of (.-sql s)))))
      (is (nil? (:error (execute! s {:command/type :site/configure :settings {:accent ""}})))))
    (testing "refusals say what to send"
      (is (re-find #"whole number from 1 to 50" (:error (execute! s {:command/type :site/configure :settings {:jump-after 0}}))))
      (is (re-find #"There is no setting colour" (:error (execute! s {:command/type :site/configure :settings {:colour "red"}}))))
      (is (re-find #"one of ar, bn, de, en" (:error (execute! s {:command/type :site/configure :settings {:language "xx"}}))))
      (is (re-find #"colour like" (:error (execute! s {:command/type :site/configure :settings {:accent "red"}})))))))

(deftest pieces
  (let [s (fresh)]
    (is (= :piece/published (:event/type (first (:events (publish! s "piece-0001"))))))
    (testing "publishing the same id again changes nothing"
      (is (= [] (:events (publish! s "piece-0001")))))
    (testing "an imported piece sorts by when it was first posted"
      (publish! s "piece-0002" :original-at "2020-01-01T00:00:00Z" :source "import:instagram")
      (publish! s "piece-0003")
      (is (= ["piece-0003" "piece-0001" "piece-0002"] (map :id (site/pieces (.-sql s))))))
    (testing "paging continues after a piece"
      (is (= ["piece-0001" "piece-0002"] (map :id (site/pieces (.-sql s) "piece-0003")))))
    (testing "pieces of the same time page without a gap"
      (let [t (fresh)]
        (doseq [id ["same-0001" "same-0002" "same-0003"]]
          (publish! t id :original-at "2021-01-01T00:00:00Z"))
        (is (= ["same-0003" "same-0002" "same-0001"] (map :id (site/pieces (.-sql t)))))
        (is (= ["same-0002" "same-0001"] (map :id (site/pieces (.-sql t) "same-0003"))))))
    (testing "a bad video is refused"
      (is (re-find #"width and height" (:error (execute! s {:command/type :piece/publish :video (dissoc video :width)}))))
      (is (re-find #"key its upload" (:error (execute! s {:command/type :piece/publish :video (assoc video :key "../etc")})))))
    (testing "change and remove"
      (execute! s {:command/type :piece/change :piece/id "piece-0001" :caption "  New  "})
      (is (= "New" (:caption (site/piece-by-id (.-sql s) "piece-0001"))))
      (execute! s {:command/type :piece/remove :piece/id "piece-0001"})
      (is (nil? (site/piece-by-id (.-sql s) "piece-0001")))
      (is (re-find #"no such piece" (:error (execute! s {:command/type :piece/change :piece/id "piece-0001" :caption "x"})))))))

(deftest comments
  (let [s (fresh)
        add! (fn [id status] (execute! s {:command/type :comment/add :comment/id id :piece/id "piece-0001" :status status}))]
    (publish! s "piece-0001")
    (add! "comment-01" "visible")
    (add! "comment-02" "held")
    (is (= {"piece-0001" 1} (site/comment-counts (.-sql s))))
    (testing "three reports hide a comment"
      (execute! s {:command/type :comment/report :comment/id "comment-01"})
      (execute! s {:command/type :comment/report :comment/id "comment-01"})
      (is (= [:comment/reported :comment/hidden]
             (map :event/type (:events (execute! s {:command/type :comment/report :comment/id "comment-01"})))))
      (is (= {} (site/comment-counts (.-sql s)))))
    (testing "the creator shows it again, the reports start over"
      (execute! s {:command/type :comment/show :comment/id "comment-01"})
      (is (= {"piece-0001" 1} (site/comment-counts (.-sql s))))
      (is (= [:comment/reported] (map :event/type (:events (execute! s {:command/type :comment/report :comment/id "comment-01"}))))))
    (testing "an erased comment is gone from the read model"
      (execute! s {:command/type :comment/erase :comment/id "comment-01"})
      (is (= {} (site/comment-counts (.-sql s)))))
    (testing "no comment on a missing piece"
      (is (:error (execute! s {:command/type :comment/add :comment/id "comment-03" :piece/id "nope-nope" :status "visible"}))))))

(deftest partners
  (testing "an offer meets an offer: connected from either side"
    (let [s (fresh)]
      (execute! s {:command/type :partner/offer :domain "b.example"})
      (is (= "offered" (:state (first (site/partners (.-sql s))))))
      (is (= [:partner/connected]
             (map :event/type (:events (execute! s {:command/type :partner/receive-offer :domain "b.example" :name "B"})))))
      (is (= {:state "connected" :name "B"} (select-keys (first (site/partners (.-sql s))) [:state :name]))))
    (let [s (fresh)]
      (execute! s {:command/type :partner/receive-offer :domain "c.example" :name "C"})
      (is (= "received" (:state (first (site/partners (.-sql s) "received")))))
      (is (= [:partner/connected] (map :event/type (:events (execute! s {:command/type :partner/offer :domain "c.example"})))))))
  (testing "a declined site may ask again"
    (let [s (fresh)]
      (execute! s {:command/type :partner/receive-offer :domain "d.example"})
      (execute! s {:command/type :partner/decline :domain "d.example"})
      (is (= [:partner/offer-received] (map :event/type (:events (execute! s {:command/type :partner/receive-offer :domain "d.example"})))))))
  (testing "no partner that is no domain, and not oneself"
    (let [s (fresh)]
      (execute! s {:command/type :site/configure :settings {:domain "me.example"}})
      (is (re-find #"its domain" (:error (execute! s {:command/type :partner/offer :domain "http://x"}))))
      (is (re-find #"own partner" (:error (execute! s {:command/type :partner/offer :domain "me.example"})))))))

(deftest rebuild-gives-the-same-read-model
  (let [s (fresh)]
    (publish! s "piece-0001")
    (execute! s {:command/type :comment/add :comment/id "comment-01" :piece/id "piece-0001" :status "visible"})
    (execute! s {:command/type :site/configure :settings {:name "Ana" :comments-open false}})
    (let [before [(site/pieces (.-sql s)) (site/comment-counts (.-sql s)) (site/settings-of (.-sql s))]]
      (store/rebuild! s site/domain)
      (is (= before [(site/pieces (.-sql s)) (site/comment-counts (.-sql s)) (site/settings-of (.-sql s))])))))
