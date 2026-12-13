(ns creajump.push
  "Web Push from the site itself, without a push provider: a message
   encrypted for one browser (RFC 8291, aes128gcm) and the signed header
   that names the site to the browser's push service (VAPID, RFC 8292).
   WebCrypto only, so it runs in the Worker and in Node alike."
  (:require [clojure.string :as str]))

(defn- subtle [] (.-subtle js/crypto))

(defn encode64
  "Bytes as base64url without padding."
  [bytes]
  (let [bytes (js/Uint8Array. bytes)
        chars (array)]
    (dotimes [i (.-length bytes)]
      (.push chars (js/String.fromCharCode (aget bytes i))))
    (-> (js/btoa (.join chars ""))
        (str/replace "+" "-")
        (str/replace "/" "_")
        (str/replace #"=+$" ""))))

(defn decode64
  "The bytes of base64url text, nil when it is none."
  [s]
  (when (and (string? s) (re-matches #"[A-Za-z0-9_-]*" s))
    (let [b64 (-> s (str/replace "-" "+") (str/replace "_" "/"))
          padded (str b64 (subs "===" 0 (mod (- 4 (mod (count b64) 4)) 4)))
          binary (try (js/atob padded) (catch :default _ nil))]
      (when binary
        (let [out (js/Uint8Array. (.-length binary))]
          (dotimes [i (.-length binary)]
            (aset out i (.charCodeAt binary i)))
          out)))))

(defn- concat-bytes
  [& parts]
  (let [parts (map #(js/Uint8Array. %) parts)
        out (js/Uint8Array. (reduce + (map #(.-length %) parts)))]
    (reduce (fn [offset ^js part] (.set out part offset) (+ offset (.-length part))) 0 parts)
    out))

(defn- utf8 [s] (.encode (js/TextEncoder.) s))

(def ^:private ecdh #js {:name "ECDH" :namedCurve "P-256"})

(defn- hkdf
  "A promise of `length` bytes of HKDF-SHA-256."
  [salt ikm info length]
  (-> (.importKey (subtle) "raw" ikm "HKDF" false #js ["deriveBits"])
      (.then (fn [key] (.deriveBits (subtle) #js {:name "HKDF" :hash "SHA-256" :salt salt :info info} key (* 8 length))))
      (.then #(js/Uint8Array. %))))

(defn- fresh-keys
  "A promise of a new ECDH key pair for one message: {:private :public},
   the public key as its 65 raw bytes."
  []
  (-> (.generateKey (subtle) ecdh true #js ["deriveBits"])
      (.then (fn [^js pair]
               (.then (.exportKey (subtle) "raw" (.-publicKey pair))
                      (fn [raw] {:private (.-privateKey pair) :public (js/Uint8Array. raw)}))))))

(defn- point
  "The x and y of an uncompressed P-256 point (65 bytes), base64url."
  [public]
  {:x (encode64 (.subarray public 1 33)) :y (encode64 (.subarray public 33 65))})

(defn key-pair
  "A promise of the ECDH key pair from a private key `d` and its public
   point, both base64url: what a test gives in place of fresh keys."
  [d public]
  (let [public (decode64 public)
        {:keys [x y]} (point public)]
    (.then (.importKey (subtle) "jwk" #js {:kty "EC" :crv "P-256" :d d :x x :y y} ecdh true #js ["deriveBits"])
           (fn [private] {:private private :public public}))))

(def record-size 4096)

(defn- header
  "salt, record size, the length of the key id and the key id: the
   sender's public key."
  [salt public]
  (let [rs (js/Uint8Array. 4)]
    (.setUint32 (js/DataView. (.-buffer rs)) 0 record-size)
    (concat-bytes salt rs (js/Uint8Array. #js [(.-length public)]) public)))

(defn- content-keys
  "A promise of [key nonce] for the message (RFC 8291 section 3.3 and
   RFC 8188 section 2.2)."
  [{:keys [ua-public auth salt sender shared]}]
  (let [key-info (concat-bytes (utf8 "WebPush: info\u0000") ua-public (:public sender))]
    (.then (hkdf auth shared key-info 32)
           (fn [ikm]
             (js/Promise.all #js [(hkdf salt ikm (utf8 "Content-Encoding: aes128gcm\u0000") 16)
                                  (hkdf salt ikm (utf8 "Content-Encoding: nonce\u0000") 12)])))))

(defn encrypt
  "A promise of the body that carries `payload` (bytes) to one browser,
   from its subscription's keys `p256dh` and `auth` (base64url). One
   record, no padding. `salt` and `sender` (from `key-pair`) are for
   tests; by default both are new for every message."
  [{:keys [payload p256dh auth salt sender]}]
  (let [ua-public (decode64 p256dh)
        auth (decode64 auth)
        salt (or salt (.getRandomValues js/crypto (js/Uint8Array. 16)))]
    (-> (js/Promise.all #js [(.importKey (subtle) "raw" ua-public ecdh true #js [])
                             (or sender (fresh-keys))])
        (.then (fn [[ua-key sender]]
                 (.then (.deriveBits (subtle) #js {:name "ECDH" :public ua-key} (:private sender) 256)
                        (fn [shared]
                          (.then (content-keys {:ua-public ua-public :auth auth :salt salt
                                                :sender sender :shared (js/Uint8Array. shared)})
                                 (fn [[cek nonce]]
                                   (-> (.importKey (subtle) "raw" cek "AES-GCM" false #js ["encrypt"])
                                       (.then (fn [key]
                                                (.encrypt (subtle) #js {:name "AES-GCM" :iv nonce :tagLength 128} key
                                                          (concat-bytes payload (js/Uint8Array. #js [2])))))
                                       (.then (fn [sealed]
                                                (concat-bytes (header salt (:public sender)) sealed)))))))))))))

(defn vapid-key
  "The site's VAPID key from the secret VAPID_PRIVATE_KEY, a P-256
   private key as JWK text: {:jwk, :public}, the public key base64url
   as a page subscribes with it. nil when the text is no such key."
  [text]
  (let [^js jwk (when (string? text) (try (js/JSON.parse text) (catch :default _ nil)))
        x (some-> jwk .-x decode64)
        y (some-> jwk .-y decode64)
        d (some-> jwk .-d decode64)]
    (when (and (= "EC" (some-> jwk .-kty)) (= "P-256" (.-crv jwk))
               (= 32 (some-> x .-length)) (= 32 (some-> y .-length)) (= 32 (some-> d .-length)))
      {:jwk #js {:kty "EC" :crv "P-256" :x (.-x jwk) :y (.-y jwk) :d (.-d jwk)}
       :public (encode64 (concat-bytes (js/Uint8Array. #js [4]) x y))})))

(def token-hours
  "How long a signed header is good for. RFC 8292 allows a day; an
   hour is within what every push service takes."
  1)

(defn authorization
  "A promise of the Authorization header for the push service at
   `audience` (the origin of an endpoint): `vapid t=<JWT>, k=<key>`.
   `subject` is how the push service can reach the sender: the site's
   https address. `now` in milliseconds."
  [{:keys [jwk public]} audience subject now]
  (let [part #(encode64 (utf8 (js/JSON.stringify (clj->js %))))
        unsigned (str (part {:typ "JWT" :alg "ES256"}) "."
                      (part {:aud audience
                             :exp (+ (js/Math.floor (/ now 1000)) (* token-hours 3600))
                             :sub subject}))]
    (-> (.importKey (subtle) "jwk" jwk #js {:name "ECDSA" :namedCurve "P-256"} false #js ["sign"])
        (.then (fn [key] (.sign (subtle) #js {:name "ECDSA" :hash "SHA-256"} key (utf8 unsigned))))
        (.then (fn [signature]
                 (str "vapid t=" unsigned "." (encode64 signature) ", k=" public))))))
