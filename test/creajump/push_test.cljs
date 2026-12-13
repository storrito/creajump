(ns creajump.push-test
  (:require [cljs.test :refer [async deftest is]]
            [creajump.push :as push]))

;; RFC 8291 section 5 and appendix A: the example message, its keys and
;; the body it must become.
(def example
  {:plaintext "When I grow up, I want to be a watermelon"
   :sender-private "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"
   :sender-public "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"
   :ua-public "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
   :salt "DGv6ra1nlYgDCS1FRnbzlw"
   :auth "BTBZMqHH6r4Tts7J_aSIgg"
   :body (str "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml"
              "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT"
              "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN")})

(deftest base64url
  (let [bytes (js/Uint8Array. #js [0 251 255 62 63 1])]
    (is (= "APv_Pj8B" (push/encode64 bytes)))
    (is (= (vec bytes) (vec (push/decode64 "APv_Pj8B")))))
  (is (nil? (push/decode64 "not base64!")))
  (is (nil? (push/decode64 nil))))

(deftest the-rfc-example
  (async done
    (-> (push/key-pair (:sender-private example) (:sender-public example))
        (.then (fn [sender]
                 (push/encrypt {:payload (.encode (js/TextEncoder.) (:plaintext example))
                                :p256dh (:ua-public example)
                                :auth (:auth example)
                                :salt (push/decode64 (:salt example))
                                :sender sender})))
        (.then (fn [body] (is (= (:body example) (push/encode64 body)))))
        (.catch (fn [e] (is (nil? e))))
        (.finally done))))

(deftest fresh-keys-for-every-message
  (async done
    (-> (js/Promise.all #js [(push/encrypt {:payload (js/Uint8Array. #js [1 2 3]) :p256dh (:ua-public example) :auth (:auth example)})
                             (push/encrypt {:payload (js/Uint8Array. #js [1 2 3]) :p256dh (:ua-public example) :auth (:auth example)})])
        (.then (fn [[a b]]
                 (is (= (+ 86 3 1 16) (.-length a)) "header, payload, delimiter, tag")
                 (is (not= (push/encode64 a) (push/encode64 b)))))
        (.catch (fn [e] (is (nil? e))))
        (.finally done))))

(def test-jwk
  "A key made for these tests only."
  (js/JSON.stringify #js {:kty "EC" :crv "P-256"
                          :d "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"
                          :x "_jP0qw3qcZFNtVgj9ztUlI9BMG2SBzLbuaWaUyhkgiA"
                          :y "Dll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"}))

(deftest the-vapid-key
  (is (= (:sender-public example) (:public (push/vapid-key test-jwk))) "the public key a page subscribes with")
  (is (nil? (push/vapid-key "{\"kty\":\"EC\"}")))
  (is (nil? (push/vapid-key "not json")))
  (is (nil? (push/vapid-key nil))))

(defn- verify
  "Whether the JWT's signature holds under the public key."
  [jwt public]
  (let [[header claims signature] (.split jwt ".")
        raw (push/decode64 public)]
    (-> (.importKey (.-subtle js/crypto) "raw" raw #js {:name "ECDSA" :namedCurve "P-256"} false #js ["verify"])
        (.then (fn [key]
                 (.verify (.-subtle js/crypto) #js {:name "ECDSA" :hash "SHA-256"} key
                          (push/decode64 signature) (.encode (js/TextEncoder.) (str header "." claims))))))))

(deftest the-signed-header
  (async done
    (let [key (push/vapid-key test-jwk)
          now 1765000000000]
      (-> (push/authorization key "https://fcm.googleapis.com" "https://example.com" now)
          (.then (fn [header]
                   (let [[_ jwt k] (re-matches #"vapid t=([^,]+), k=(.+)" header)
                         claims (js/JSON.parse (.decode (js/TextDecoder.) (push/decode64 (second (.split jwt ".")))))]
                     (is (= (:public key) k))
                     (is (= "https://fcm.googleapis.com" (.-aud claims)))
                     (is (= "https://example.com" (.-sub claims)))
                     (is (= (+ 1765000000 3600) (.-exp claims)))
                     (verify jwt k))))
          (.then (fn [valid?] (is (true? valid?))))
          (.catch (fn [e] (is (nil? e))))
          (.finally done)))))
