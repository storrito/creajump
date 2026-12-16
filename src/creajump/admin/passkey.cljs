(ns creajump.admin.passkey
  "Passkeys in the browser: the site's requests (JSON, binary parts as
   base64url) turned into what `navigator.credentials` takes, and its
   answers back into JSON for the site. No library: the few parts are
   converted by hand, so older browsers without `toJSON()` work too.")

(defn supported? [] (some? (.-PublicKeyCredential js/window)))

(defn- ->buffer
  [text]
  (let [s (js/atob (str (-> text (.replace (js/RegExp. "-" "g") "+") (.replace (js/RegExp. "_" "g") "/"))
                        (apply str (repeat (mod (- 4 (mod (count text) 4)) 4) "="))))
        out (js/Uint8Array. (count s))]
    (dotimes [i (count s)] (aset out i (.charCodeAt s i)))
    (.-buffer out)))

(defn- ->text
  [buffer]
  (when buffer
    (-> (js/btoa (apply str (map #(js/String.fromCharCode %) (array-seq (js/Uint8Array. buffer)))))
        (.replace (js/RegExp. "\\+" "g") "-") (.replace (js/RegExp. "/" "g") "_") (.replace (js/RegExp. "=+$") ""))))

(defn- with-ids
  [descriptors]
  (to-array (map (fn [{:keys [type id]}] #js {:type type :id (->buffer id)}) descriptors)))

(defn create!
  "A promise of a new passkey's answer to the site's request `options`."
  [{:keys [challenge user excludeCredentials] :as options}]
  (let [public-key (doto (clj->js (dissoc options :challenge :user :excludeCredentials))
                     (aset "challenge" (->buffer challenge))
                     (aset "user" #js {:id (->buffer (:id user)) :name (:name user) :displayName (:displayName user)})
                     (aset "excludeCredentials" (with-ids excludeCredentials)))]
    (.then (.create js/navigator.credentials #js {:publicKey public-key})
           (fn [^js credential]
             (let [^js response (.-response credential)]
               {:id (.-id credential)
                :type (.-type credential)
                :authenticatorAttachment (.-authenticatorAttachment credential)
                :response {:clientDataJSON (->text (.-clientDataJSON response))
                           :attestationObject (->text (.-attestationObject response))}})))))

(defn get!
  "A promise of a passkey's answer to the site's login request."
  [{:keys [challenge allowCredentials] :as options}]
  (let [public-key (doto (clj->js (dissoc options :challenge :allowCredentials))
                     (aset "challenge" (->buffer challenge))
                     (aset "allowCredentials" (with-ids allowCredentials)))]
    (.then (.get js/navigator.credentials #js {:publicKey public-key})
           (fn [^js credential]
             (let [^js response (.-response credential)]
               {:id (.-id credential)
                :type (.-type credential)
                :authenticatorAttachment (.-authenticatorAttachment credential)
                :response {:clientDataJSON (->text (.-clientDataJSON response))
                           :authenticatorData (->text (.-authenticatorData response))
                           :signature (->text (.-signature response))
                           :userHandle (->text (.-userHandle response))}})))))

(defn this-device?
  "A promise of whether this device can keep a passkey itself (face,
   fingerprint or PIN), not only borrow a phone's."
  []
  (if-let [f (some-> js/window .-PublicKeyCredential .-isUserVerifyingPlatformAuthenticatorAvailable)]
    (-> (.call f (.-PublicKeyCredential js/window)) (.catch (fn [_] false)))
    (js/Promise.resolve false)))

(defn device-label
  "What the passkey is called in the list: the kind of device."
  []
  (let [ua (.-userAgent js/navigator)
        touch? (< 1 (or (.-maxTouchPoints js/navigator) 0))]
    (cond
      (re-find #"iPhone" ua) "iPhone"
      (or (re-find #"iPad" ua) (and touch? (re-find #"Macintosh" ua))) "iPad"
      (re-find #"Android" ua) (if (re-find #"Mobile" ua) "Android phone" "Android tablet")
      (re-find #"Macintosh" ua) "Mac"
      (re-find #"Windows" ua) "Windows PC"
      (re-find #"CrOS" ua) "Chromebook"
      (re-find #"Linux" ua) "Linux computer"
      :else "Passkey")))

(defn phone?
  "Whether this looks like a phone or tablet: no QR code to scan then."
  []
  (boolean (or (re-find #"(?i)iphone|ipad|android|mobile" (.-userAgent js/navigator))
               (.-matches (js/matchMedia "(pointer: coarse)")))))

(defn ios? []
  (let [ua (.-userAgent js/navigator)]
    (boolean (or (re-find #"iPhone|iPad" ua)
                 (and (re-find #"Macintosh" ua) (< 1 (or (.-maxTouchPoints js/navigator) 0)))))))

(defn standalone?
  "Whether the page runs from the home screen already."
  []
  (or (.-matches (js/matchMedia "(display-mode: standalone)"))
      (true? (.-standalone js/navigator))))

(defn problem
  "The word key for why a passkey step failed in the browser."
  [^js e]
  (case (.-name e)
    "NotAllowedError" :admin/cancelled
    "AbortError" :admin/cancelled
    "InvalidStateError" :admin/already
    nil))
