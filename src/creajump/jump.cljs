(ns creajump.jump
  "Which partner a visitor jumps to, and where partners' pieces go in
   the feed. Plain functions, the same in the page and in the tests.

   The give-back rule: a site counts the visitors each partner sent it
   (arrivals and views of its pieces on the partner's site), which it
   can trust because it saw them itself, and shows each partner in
   proportion to that. A new partner starts with `credit`, so it is
   shown before it could send anybody.")

(def credit
  "What a partner counts as before it sent anyone."
  20)

(defn weights
  "Partner domain to weight, from the connected partners and the
   visitors received from each."
  [partners received]
  (into {} (map (fn [domain] [domain (+ credit (get received domain 0))])) partners))

(defn pick
  "A partner domain drawn by weight with `r` in [0, 1), skipping
   `avoid` when there is another. nil without partners."
  [weights r avoid]
  (let [choices (if (and avoid (> (count weights) 1)) (dissoc weights avoid) weights)
        total (reduce + 0 (vals choices))]
    (when (pos? total)
      (loop [[[domain w] & more] (sort-by key choices)
             left (* r total)]
        (if (or (empty? more) (< left w))
          domain
          (recur more (- left w)))))))

(defn slots
  "The feed as slots: `own-count` of the creator's pieces, a partner
   slot after every `every` of them. Each slot is [:own index] or
   [:partner n], n counting the partner slots from 0."
  [own-count every]
  (loop [i 0 n 0 out []]
    (if (>= i own-count)
      out
      (let [out (conj out [:own i])
            i (inc i)]
        (if (and (pos? every) (zero? (mod i every)))
          (recur i (inc n) (conj out [:partner n]))
          (recur i n out))))))
