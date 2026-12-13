(ns creajump.jump-test
  (:require [cljs.test :refer [deftest is testing]]
            [creajump.jump :as jump]
            [creajump.text :as text]))

(deftest weights-follow-what-partners-sent
  (is (= {"a.example" 20 "b.example" 120}
         (jump/weights ["a.example" "b.example"] {"b.example" 100 "x.example" 5}))))

(deftest pick-by-weight
  (let [w {"a.example" 20 "b.example" 80}]
    (is (= "a.example" (jump/pick w 0 nil)))
    (is (= "a.example" (jump/pick w 0.19 nil)))
    (is (= "b.example" (jump/pick w 0.2 nil)))
    (is (= "b.example" (jump/pick w 0.999 nil)))
    (testing "the partner just shown is skipped when there is another"
      (is (= "b.example" (jump/pick w 0 "a.example")))
      (is (= "a.example" (jump/pick {"a.example" 1} 0.5 "a.example"))))
    (is (nil? (jump/pick {} 0.5 nil)))))

(deftest slots
  (is (= [[:own 0] [:own 1] [:partner 0] [:own 2] [:own 3] [:partner 1] [:own 4]]
         (jump/slots 5 2)))
  (is (= [] (jump/slots 0 6))))

(deftest texts
  (is (= "example.com" (text/domain-of "https://Example.com/path?x")))
  (is (= "tv.example.com" (text/domain-of "tv.example.com:443")))
  (is (nil? (text/domain-of "localhost")))
  (is (text/media-key? "media/abcdefgh12.mp4"))
  (is (not (text/media-key? "media/../x.mp4")))
  (is (text/link? "visit www.spam.example now"))
  (is (text/link? "cheap at shop.xyz"))
  (is (not (text/link? "Great video! 10/10. See you.")))
  (is (= "Ana B" (text/clean-name "  Ana \n B ")))
  (is (nil? (text/clean-comment "   ")))
  (is (= "a\n\n\nb" (text/clean-comment "a\n\n\n\n\n\nb")))
  (is (text/email? "ana@example.com"))
  (is (not (text/email? "ana@example")))
  (is (text/instant? "2024-05-01T10:00:00Z"))
  (is (not (text/instant? "yesterday"))))
