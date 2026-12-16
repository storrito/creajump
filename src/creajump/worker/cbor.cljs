(ns creajump.worker.cbor
  "Just enough CBOR (RFC 8949) to read what a passkey hands over when it
   is made: the attestation object and the public key in it (a COSE
   key). Integers, byte and text strings, arrays, maps, true, false and
   null; nothing else is in them.")

(defn- head
  "The argument of the item at `i` and where its content starts."
  [^js bytes i]
  (let [info (bit-and (aget bytes i) 0x1f)
        at (inc i)
        big (fn [n] (reduce (fn [acc k] (+ (* acc 256) (aget bytes (+ at k)))) 0 (range n)))]
    (cond
      (< info 24) [info at]
      (= info 24) [(big 1) (+ at 1)]
      (= info 25) [(big 2) (+ at 2)]
      (= info 26) [(big 4) (+ at 4)]
      (= info 27) [(big 8) (+ at 8)]
      :else (throw (ex-info "CBOR: unsupported length" {:at i})))))

(defn decode-at
  "The item at `i` of `bytes` and the index after it."
  [^js bytes i]
  (when (<= (.-length bytes) i)
    (throw (ex-info "CBOR: ends too early" {:at i})))
  (let [major (bit-shift-right (aget bytes i) 5)
        [n at] (head bytes i)]
    (case major
      0 [n at]
      1 [(- -1 n) at]
      2 (do (when (< (.-length bytes) (+ at n)) (throw (ex-info "CBOR: ends too early" {:at at})))
            [(.slice bytes at (+ at n)) (+ at n)])
      3 [(.decode (js/TextDecoder.) (.slice bytes at (+ at n))) (+ at n)]
      4 (loop [k 0 at at out []]
          (if (= k n)
            [out at]
            (let [[v at] (decode-at bytes at)] (recur (inc k) at (conj out v)))))
      5 (loop [k 0 at at out {}]
          (if (= k n)
            [out at]
            (let [[key at] (decode-at bytes at)
                  [v at] (decode-at bytes at)]
              (recur (inc k) at (assoc out key v)))))
      7 (case (bit-and (aget bytes i) 0x1f)
          20 [false (inc i)]
          21 [true (inc i)]
          22 [nil (inc i)]
          (throw (ex-info "CBOR: unsupported simple value" {:at i})))
      (throw (ex-info "CBOR: unsupported item" {:at i :major major})))))

(defn decode
  "The first item of `bytes`, nil when they hold none."
  [bytes]
  (try (first (decode-at bytes 0)) (catch :default _ nil)))
