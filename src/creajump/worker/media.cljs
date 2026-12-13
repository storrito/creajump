(ns creajump.worker.media
  "The site's files in the R2 bucket `MEDIA`: uploads in parts (a video
   from a phone is larger than one request may be), and serving them
   with ranges, which a video player asks for.

   Where visitors get the files from: `MEDIA_ORIGIN` when it is set, a
   custom domain on the bucket (`media.example.com`) that Cloudflare's
   cache serves without the Worker; else `/media/<key>` through the
   Worker. The custom domain is what keeps a busy site cheap: a cached
   file costs no Worker request and no R2 read."
  (:require [clojure.string :as str]
            [creajump.text :as text]
            [creajump.worker.http :as http]))

(def content-types
  {"mp4" "video/mp4" "mov" "video/quicktime" "webm" "video/webm"
   "jpg" "image/jpeg" "jpeg" "image/jpeg" "png" "image/png" "webp" "image/webp"})

(def extensions
  (into {"image/jpeg" "jpg"} (map (fn [[ext type]] [type ext])) (dissoc content-types "jpeg" "jpg")))

(def part-size
  "The size of one part of an upload: below the 100 MB a request to the
   Worker may carry, above the 5 MiB R2 asks of every part but the last."
  (* 20 1024 1024))

(def file-limit
  "The largest file one upload may be."
  (* 4 1024 1024 1024))

(def ^:private immutable
  "A file under a key never changes (a new upload gets a new key), so
   every cache may keep it for a year: the bucket's own domain serves it
   with this header too."
  "public, max-age=31536000, immutable")

(defn url
  "Where a visitor gets the file `key`."
  [^js env key]
  (when key
    (if-some [origin (http/secret env "MEDIA_ORIGIN")]
      (str (str/replace origin #"/$" "") "/" key)
      (str "/" key))))

(defn new-key
  "A fresh key for a file of `type`, or nil for a type the site does not
   keep."
  [type]
  (when-some [ext (get extensions type)]
    (str "media/" (http/random-id 16) "." ext)))

(defn start
  "Starts an upload in parts: a promise of the key and the upload's id."
  [^js bucket type]
  (if-some [key (new-key type)]
    (.then (.createMultipartUpload bucket key #js {:httpMetadata #js {:contentType type :cacheControl immutable}})
           (fn [^js upload]
             {:key key :upload-id (.-uploadId upload) :part-size part-size}))
    (js/Promise.resolve nil)))

(defn put-part
  "A promise of the etag of part `n` (from 1) of the upload."
  [^js bucket key upload-id n ^js request]
  (let [^js upload (.resumeMultipartUpload bucket key upload-id)]
    (.then (.uploadPart upload n (.-body request))
           (fn [^js part] {:part n :etag (.-etag part)}))))

(defn complete
  [^js bucket key upload-id parts]
  (let [^js upload (.resumeMultipartUpload bucket key upload-id)]
    (.then (.complete upload (clj->js (map (fn [{:keys [part etag]}] {:partNumber part :etag etag}) parts)))
           (fn [^js object] {:key key :bytes (.-size object)}))))

(defn put-small
  "A file of at most one part, in one request: the poster or an avatar."
  [^js bucket type ^js request]
  (if-some [key (new-key type)]
    (.then (.put bucket key (.-body request) #js {:httpMetadata #js {:contentType type :cacheControl immutable}})
           (fn [^js object] {:key key :bytes (.-size object)}))
    (js/Promise.resolve nil)))

(defn delete
  [^js bucket key]
  (when (text/media-key? key)
    (.delete bucket key)))

(defn serve
  "A promise of the Response for the file `key`, with the ranges and
   the conditions the request's headers ask for."
  [^js bucket key ^js request]
  (let [ext (some-> (re-find #"\.([a-z0-9]+)$" key) second)
        wanted (.-headers request)
        ranged? (some? (.get wanted "range"))]
    (if-not (text/media-key? key)
      (js/Promise.resolve (js/Response. "not found" #js {:status 404}))
      (-> (.get bucket key (if ranged? #js {:range wanted :onlyIf wanted} #js {:onlyIf wanted}))
          (.then (fn [^js object]
                   (if (nil? object)
                     (js/Response. "not found" #js {:status 404})
                     (let [headers (js/Headers.)
                           ^js range (.-range object)
                           size (.-size object)]
                       (.set headers "content-type" (get content-types ext "application/octet-stream"))
                       (.set headers "etag" (.-httpEtag object))
                       (.set headers "accept-ranges" "bytes")
                       ;; a key is never reused for other bytes
                       (.set headers "cache-control" immutable)
                       (.set headers "x-content-type-options" "nosniff")
                       (.set headers "content-security-policy" "default-src 'none'; sandbox")
                       (.set headers "access-control-allow-origin" "*")
                       (cond
                         (nil? (.-body object))
                         (js/Response. nil #js {:status 304 :headers headers})

                         (and ranged? range (some? (.-offset range)))
                         (let [offset (.-offset range)
                               length (or (.-length range) (- size offset))]
                           (.set headers "content-range" (str "bytes " offset "-" (+ offset length -1) "/" size))
                           (.set headers "content-length" (str length))
                           (js/Response. (.-body object) #js {:status 206 :headers headers}))

                         (and ranged? range (some? (.-suffix range)))
                         (let [length (min size (.-suffix range))]
                           (.set headers "content-range" (str "bytes " (- size length) "-" (dec size) "/" size))
                           (.set headers "content-length" (str length))
                           (js/Response. (.-body object) #js {:status 206 :headers headers}))

                         :else
                         (do (.set headers "content-length" (str size))
                             (js/Response. (.-body object) #js {:status 200 :headers headers})))))))))))
