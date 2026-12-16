(ns creajump.admin.upload
  "A video from the creator's phone or computer to the site: its size
   and length read by the browser, a poster drawn from it, the file sent
   in parts, then the piece published. No transcoding: the file goes up
   as it is, so it should be an MP4 (H.264) to play everywhere."
  (:require [clojure.string :as str]))

(defn- authorized
  "The login's token as a header; none before logging in."
  [token]
  (if token #js {"authorization" (str "Bearer " token)} #js {}))

(defn- json-or-throw
  [^js response]
  (.then (.json response)
         (fn [body]
           (if (.-ok response)
             (js->clj body :keywordize-keys true)
             (throw (doto (js/Error. (or (.-error body) (str "HTTP " (.-status response))))
                      (aset "status" (.-status response))))))))

(defn api
  "A promise of the admin API's JSON answer; refusals throw with their
   sentence."
  [token method path body]
  (-> (js/fetch (str "/admin/api/" path)
                #js {:method method
                     :headers (doto (authorized token) (aset "content-type" "application/json"))
                     :body (when (some? body) (js/JSON.stringify (clj->js body)))})
      (.then json-or-throw)))

(defn- put-bytes
  [token path ^js blob]
  (-> (js/fetch (str "/admin/api/" path) #js {:method "PUT" :headers (authorized token) :body blob})
      (.then json-or-throw)))

(defn metadata
  "A promise of the video's width, height and length, and a poster as a
   JPEG blob drawn a second in (or at the middle of a shorter one)."
  [^js file]
  (js/Promise.
   (fn [resolve reject]
     (let [url (js/URL.createObjectURL file)
           ^js video (js/document.createElement "video")
           fail (fn [] (js/URL.revokeObjectURL url) (reject (js/Error. "This file cannot be played in the browser. Is it an MP4?")))]
       (set! (.-muted video) true)
       (set! (.-playsInline video) true)
       (set! (.-preload video) "auto")
       (set! (.-onerror video) fail)
       (set! (.-onloadedmetadata video)
             (fn []
               (set! (.-currentTime video) (min 1 (/ (.-duration video) 2)))))
       (set! (.-onseeked video)
             (fn []
               (let [w (.-videoWidth video)
                     h (.-videoHeight video)
                     scale (min 1 (/ 1080 (max w h)))
                     ^js canvas (js/document.createElement "canvas")]
                 (set! (.-width canvas) (js/Math.round (* w scale)))
                 (set! (.-height canvas) (js/Math.round (* h scale)))
                 (.drawImage (.getContext canvas "2d") video 0 0 (.-width canvas) (.-height canvas))
                 (.toBlob canvas
                          (fn [poster]
                            (js/URL.revokeObjectURL url)
                            (resolve {:width w :height h :duration (.-duration video) :poster poster}))
                          "image/jpeg" 0.82))))
       (set! (.-src video) url)))))

(defn- upload-parts
  "Sends `file` in the parts the Worker asked for; `progress` gets the
   share done, 0 to 1."
  [token ^js file type progress]
  (.then (api token "POST" "uploads" {:type type})
         (fn [{:keys [key upload-id part-size]}]
           (let [n (max 1 (js/Math.ceil (/ (.-size file) part-size)))]
             (letfn [(step [i parts]
                       (if (> i n)
                         (api token "POST" "uploads/complete" {:key key :upload-id upload-id :parts parts})
                         (let [blob (.slice file (* (dec i) part-size) (min (.-size file) (* i part-size)))]
                           (.then (put-bytes token (str "uploads/part?key=" (js/encodeURIComponent key)
                                                        "&upload=" (js/encodeURIComponent upload-id) "&n=" i)
                                             blob)
                                  (fn [part]
                                    (progress (/ i n))
                                    (step (inc i) (conj parts part)))))))]
               (step 1 []))))))

(defn file-type
  [^js file]
  (let [type (.-type file)
        name (str/lower-case (.-name file))]
    (cond
      (seq type) type
      (str/ends-with? name ".mp4") "video/mp4"
      (str/ends-with? name ".mov") "video/quicktime"
      (str/ends-with? name ".webm") "video/webm")))

(defn publish!
  "A promise of the published piece's id, from a video file and its
   caption."
  [token ^js file caption progress]
  (let [type (file-type file)]
    (.then (metadata file)
           (fn [{:keys [width height duration poster]}]
             (-> (js/Promise.all #js [(upload-parts token file type progress)
                                      (put-bytes token "files?type=image/jpeg" poster)])
                 (.then (fn [[video poster]]
                          (api token "POST" "pieces"
                               {:video {:key (:key video) :type type :width width :height height
                                        :duration duration :bytes (.-size file)}
                                :poster {:key (:key poster)}
                                :caption caption})))
                 (.then :id))))))

(def avatar-size
  "The avatar's side in pixels: what a home screen icon wants."
  512)

(defn- square-png
  "A promise of the picture cut to its middle square, `avatar-size`
   pixels, as a PNG blob."
  [^js file]
  (.then (js/createImageBitmap file)
         (fn [^js bitmap]
           (let [side (min (.-width bitmap) (.-height bitmap))
                 ^js canvas (js/document.createElement "canvas")]
             (set! (.-width canvas) avatar-size)
             (set! (.-height canvas) avatar-size)
             (.drawImage (.getContext canvas "2d") bitmap
                         (/ (- (.-width bitmap) side) 2) (/ (- (.-height bitmap) side) 2) side side
                         0 0 avatar-size avatar-size)
             (js/Promise. (fn [resolve reject]
                            (.toBlob canvas #(if % (resolve %) (reject (js/Error. "The picture could not be read."))) "image/png")))))))

(defn put-avatar!
  "A promise of the key of the avatar: the picture as a square PNG, so
   it serves as the home screen icon and in notifications too."
  [token ^js file]
  (-> (square-png file)
      (.then (fn [png] (put-bytes token "files?type=image/png" png)))
      (.then :key)))
