(ns creajump.passkey-test
  "The byte work of passkeys: CBOR, COSE keys, DER signatures, the
   agent key's expiry. The whole login runs in test/worker/team.test.mjs."
  (:require [cljs.test :refer [deftest is testing]]
            [creajump.worker.auth :as auth]
            [creajump.worker.cbor :as cbor]
            [creajump.worker.passkey :as passkey]))

(defn- bytes [& xs] (js/Uint8Array.from (clj->js xs)))

(deftest cbor-reads-what-passkeys-send
  (testing "integers, negative ones, text, bytes, maps, arrays, simple values"
    (is (= 10 (cbor/decode (bytes 0x0a))))
    (is (= -7 (cbor/decode (bytes 0x26))))
    (is (= -257 (cbor/decode (bytes 0x39 0x01 0x00))))
    (is (= 500 (cbor/decode (bytes 0x19 0x01 0xf4))))
    (is (= "fmt" (cbor/decode (bytes 0x63 0x66 0x6d 0x74))))
    (is (= [1 2] (cbor/decode (bytes 0x82 0x01 0x02))))
    (is (= [true false nil] (cbor/decode (bytes 0x83 0xf5 0xf4 0xf6))))
    (let [m (cbor/decode (bytes 0xa2 0x01 0x02 0x03 0x42 0xaa 0xbb))]
      (is (= 2 (get m 1)))
      (is (= [0xaa 0xbb] (vec (array-seq (get m 3)))))))
  (testing "nothing, rather than a wrong value, for broken input"
    (is (nil? (cbor/decode (bytes 0x42 0xaa))))
    (is (nil? (cbor/decode (js/Uint8Array. 0))))))

(deftest cose-keys-become-jwk
  (let [x (js/Uint8Array. 32) y (doto (js/Uint8Array. 32) (aset 0 1))]
    (is (= {:alg -7 :jwk {:kty "EC" :crv "P-256" :x (passkey/bytes->b64url x) :y (passkey/bytes->b64url y)}}
           (passkey/cose->jwk {1 2 3 -7 -1 1 -2 x -3 y})))
    (is (= -8 (:alg (passkey/cose->jwk {1 1 3 -8 -1 6 -2 x}))))
    (is (nil? (passkey/cose->jwk {1 2 3 -35 -1 2 -2 x -3 y})) "P-384 is not asked for")))

(deftest der-signatures-become-raw
  (testing "r with a leading zero, s short"
    (let [r (concat [0x00 0x80] (repeat 31 1))
          s (repeat 31 2)
          der (apply bytes (concat [0x30 (+ 2 33 2 31) 0x02 33] r [0x02 31] s))
          raw (vec (array-seq (passkey/der->raw der)))]
      (is (= 64 (count raw)))
      (is (= (concat [0x80] (repeat 31 1)) (take 32 raw)))
      (is (= (concat [0] (repeat 31 2)) (drop 32 raw)))))
  (is (nil? (passkey/der->raw (bytes 0x31 0x00))))
  (is (nil? (passkey/der->raw (bytes 0x30 0x04 0x02 0x01)))))

(deftest base64url-both-ways
  (let [b (bytes 0xfb 0xff 0x00 0x10)]
    (is (= "-_8AEA" (passkey/bytes->b64url b)))
    (is (= [0xfb 0xff 0x00 0x10] (vec (array-seq (passkey/b64url->bytes "-_8AEA")))))
    (is (nil? (passkey/b64url->bytes "not base64!")))))

(deftest the-agent-key-lasts-until-its-expiry
  (let [now 1800000000000
        env (fn [key] #js {:AGENT_KEY key})
        random "abcdefghijklmnopqrstuvwxyz"]
    (is (some? (auth/agent-key (env (str (+ now 3600000) "." random)) now)))
    (is (nil? (auth/agent-key (env (str (- now 1) "." random)) now)) "expired")
    (is (nil? (auth/agent-key (env (str (+ now (* 2 24 3600000)) "." random)) now)) "longer than a day")
    (is (nil? (auth/agent-key (env "just-a-password-without-expiry") now)))
    (is (nil? (auth/agent-key (env (str (+ now 3600000) ".short")) now)) "too little randomness")
    (is (nil? (auth/agent-key #js {} now)))))
