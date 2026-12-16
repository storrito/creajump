(ns creajump.worker.passkey
  "Passkeys (WebAuthn) checked with the WebCrypto API, without a library.

   The site asks for no attestation (\"none\"), so making a passkey needs
   no certificates: the attestation object carries the authenticator
   data, and in it the new public key as a COSE key. What makes the key
   trusted is the invite, or the login, it is made under. Logging in
   checks the signature over the authenticator data and the hash of the
   client data, as the WebAuthn spec says.

   Keys: ES256 (-7, phones and most password managers), EdDSA (-8) and
   RS256 (-257, Windows Hello). They are kept as JWK text."
  (:require [creajump.worker.cbor :as cbor]))

(def algorithms
  "The COSE algorithms the site accepts, preferred first."
  [-7 -8 -257])

(defn bytes->b64url
  "Base64url without padding of a Uint8Array or ArrayBuffer."
  [bytes]
  (let [bytes (js/Uint8Array. bytes)
        binary (apply str (map #(js/String.fromCharCode %) (array-seq bytes)))]
    (-> (js/btoa binary) (.replace (js/RegExp. "\\+" "g") "-") (.replace (js/RegExp. "/" "g") "_")
        (.replace (js/RegExp. "=+$") ""))))

(defn b64url->bytes
  "The Uint8Array of a base64url text, nil when it is none."
  [text]
  (when (and (string? text) (re-matches #"[A-Za-z0-9_-]*" text))
    (try
      (let [padded (str (-> text (.replace (js/RegExp. "-" "g") "+") (.replace (js/RegExp. "_" "g") "/"))
                        (apply str (repeat (mod (- 4 (mod (count text) 4)) 4) "=")))
            binary (js/atob padded)
            out (js/Uint8Array. (count binary))]
        (dotimes [i (count binary)] (aset out i (.charCodeAt binary i)))
        out)
      (catch :default _ nil))))

(defn random-text
  "`n` random bytes as base64url: codes, tokens, ids and challenges."
  [n]
  (bytes->b64url (js/crypto.getRandomValues (js/Uint8Array. n))))

(defn sha256
  "A promise of the SHA-256 of a text or bytes, as a Uint8Array."
  [x]
  (.then (.digest js/crypto.subtle "SHA-256" (if (string? x) (.encode (js/TextEncoder.) x) x))
         #(js/Uint8Array. %)))

(defn hash-text
  "A promise of the base64url SHA-256 of a text: how codes and tokens
   are kept, so that a copy of the tables logs nobody in."
  [text]
  (.then (sha256 text) bytes->b64url))

(defn- equal-bytes?
  [^js a ^js b]
  (and (= (.-length a) (.-length b))
       (every? true? (map = (array-seq a) (array-seq b)))))

(defn- uint
  [^js bytes at n]
  (reduce (fn [acc k] (+ (* acc 256) (aget bytes (+ at k)))) 0 (range n)))

(defn auth-data
  "What the site reads of authenticator data: the hash of the relying
   party id, the flags, the signature counter and, when a passkey is
   being made, its id and public key (a COSE key)."
  [^js bytes]
  (when (and bytes (<= 37 (.-length bytes)))
    (let [flags (aget bytes 32)
          data {:rp-id-hash (.slice bytes 0 32)
                :user-present? (pos? (bit-and flags 0x01))
                :user-verified? (pos? (bit-and flags 0x04))
                :sign-count (uint bytes 33 4)}]
      (if (and (pos? (bit-and flags 0x40)) (<= 55 (.-length bytes)))
        (let [id-length (uint bytes 53 2)
              id (.slice bytes 55 (+ 55 id-length))
              cose (try (first (cbor/decode-at bytes (+ 55 id-length))) (catch :default _ nil))]
          (assoc data :credential-id (bytes->b64url id) :cose-key cose))
        data))))

(defn attestation->auth-data
  "The authenticator data inside an attestation object (base64url)."
  [text]
  (let [object (some-> (b64url->bytes text) cbor/decode)]
    (when (map? object)
      (let [data (get object "authData")]
        (when (instance? js/Uint8Array data) data)))))

(defn cose->jwk
  "A COSE public key as the JWK WebCrypto imports, and its algorithm:
   `{:alg -7 :jwk {...}}`, nil for any other kind of key."
  [cose]
  (when (map? cose)
    (let [kty (get cose 1)
          alg (get cose 3)
          b64 #(some-> % bytes->b64url)]
      (cond
        (and (= 2 kty) (= -7 alg) (= 1 (get cose -1)))
        {:alg -7 :jwk {:kty "EC" :crv "P-256" :x (b64 (get cose -2)) :y (b64 (get cose -3))}}

        (and (= 1 kty) (= -8 alg) (= 6 (get cose -1)))
        {:alg -8 :jwk {:kty "OKP" :crv "Ed25519" :x (b64 (get cose -2))}}

        (and (= 3 kty) (= -257 alg))
        {:alg -257 :jwk {:kty "RSA" :n (b64 (get cose -1)) :e (b64 (get cose -2))}}))))

(defn client-data
  "The client data JSON (base64url) as a map with its bytes, nil when it
   is none."
  [text]
  (when-some [bytes (b64url->bytes text)]
    (try
      (let [parsed (js->clj (js/JSON.parse (.decode (js/TextDecoder.) bytes)) :keywordize-keys true)]
        (when (map? parsed) (assoc parsed :bytes bytes)))
      (catch :default _ nil))))

(defn client-data-problem
  "Why the client data does not belong to this request, or nil."
  [data {:keys [type origin]}]
  (cond
    (nil? data) "The passkey answer is incomplete."
    (not= type (:type data)) "That is a different kind of passkey answer."
    (not= origin (:origin data)) "The passkey answer comes from another site."))

(defn auth-data-problem
  "A promise of why the authenticator data does not do for `rp-id`, or
   nil. Someone must have been there and been verified: face,
   fingerprint or the device's PIN."
  [data rp-id]
  (if (nil? data)
    (js/Promise.resolve "The passkey answer is incomplete.")
    (.then (sha256 rp-id)
           (fn [expected]
             (cond
               (not (equal-bytes? expected (:rp-id-hash data))) "That passkey is for another site."
               (not (:user-present? data)) "The passkey was used without anyone there."
               (not (:user-verified? data)) "The passkey needs your face, fingerprint or device PIN.")))))

(defn- der-length
  "The length at `i` of a DER value and where its content starts."
  [^js der i]
  (let [b (aget der i)]
    (if (< b 0x80)
      [b (inc i)]
      (let [n (bit-and b 0x7f)]
        [(uint der (inc i) n) (+ i 1 n)]))))

(defn der->raw
  "An ECDSA signature in DER (as authenticators make it) as the 64 bytes
   r and s that WebCrypto verifies, nil when it is no such signature."
  [^js der]
  (try
    (when (and der (= 0x30 (aget der 0)))
      (let [[_ i] (der-length der 1)
            int-at (fn [i]
                     (when (= 0x02 (aget der i))
                       (let [[n start] (der-length der (inc i))]
                         [(.slice der start (+ start n)) (+ start n)])))
            [r i] (int-at i)
            [s _] (when i (int-at i))
            fit (fn [^js x]
                  (let [x (loop [x x] (if (and (< 32 (.-length x)) (zero? (aget x 0))) (recur (.slice x 1)) x))]
                    (when (<= (.-length x) 32)
                      (doto (js/Uint8Array. 32) (.set x (- 32 (.-length x)))))))
            r (some-> r fit)
            s (some-> s fit)]
        (when (and r s)
          (doto (js/Uint8Array. 64) (.set r 0) (.set s 32)))))
    (catch :default _ nil)))

(defn- import-params
  [alg]
  (case alg
    -7 #js {:name "ECDSA" :namedCurve "P-256"}
    -8 #js {:name "Ed25519"}
    -257 #js {:name "RSASSA-PKCS1-v1_5" :hash "SHA-256"}
    nil))

(defn import-key
  "A promise of the CryptoKey of a public key (JWK text or map) for COSE
   algorithm `alg`, rejected when it is none."
  [jwk alg]
  (let [params (import-params alg)
        jwk (if (string? jwk) (js/JSON.parse jwk) (clj->js jwk))]
    (if params
      (.importKey js/crypto.subtle "jwk" jwk params false #js ["verify"])
      (js/Promise.reject (js/Error. "unsupported key")))))

(defn verify
  "A promise of whether `signature` (bytes) signs the authenticator data
   followed by the SHA-256 of the client data, with the public key `jwk`
   of algorithm `alg`."
  [jwk alg ^js auth-bytes ^js client-bytes ^js signature]
  (-> (js/Promise.all #js [(import-key jwk alg) (sha256 client-bytes)])
      (.then (fn [^js results]
               (let [key (aget results 0)
                     ^js client-hash (aget results 1)
                     signed (doto (js/Uint8Array. (+ (.-length auth-bytes) 32))
                              (.set auth-bytes 0)
                              (.set client-hash (.-length auth-bytes)))]
                 (case alg
                   -7 (if-some [raw (der->raw signature)]
                        (.verify js/crypto.subtle #js {:name "ECDSA" :hash "SHA-256"} key raw signed)
                        false)
                   -8 (.verify js/crypto.subtle "Ed25519" key signature signed)
                   -257 (.verify js/crypto.subtle "RSASSA-PKCS1-v1_5" key signature signed)
                   false))))
      (.catch (fn [_] false))))
