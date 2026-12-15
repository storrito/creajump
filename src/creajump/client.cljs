(ns creajump.client
  "The feed page: the creator's pieces one screen each, swiped up and
   down, with a partner's piece after every `jump-after` of them.
   Swiping left goes to the partner's site, swiping right back.

   The page is drawn from one atom with Replicant. What a visitor does
   comes in as data (`act!`); requests and the videos' playing are
   effects done here. Nothing is stored about a visitor on the server
   but the counts, and a follower's push subscription; likes, what was
   seen and the name for comments stay in this browser."
  (:require [clojure.string :as str]
            [creajump.client.follow :as follow]
            [creajump.client.net :as net]
            [creajump.client.view :as view]
            [creajump.i18n :as i18n]
            [creajump.jump :as jump]
            [creajump.languages :as languages]
            [replicant.dom :as replicant]))

(defonce !state (atom {:sound? false :sheet nil :current 0 :partner-slots {} :partner-feeds {}
                       :language "en" :dictionary i18n/english
                       :liked (set (net/stored "creajump:liked"))
                       :name (or (net/stored "creajump:name") "")}))

(defonce !counts (atom {:views {} :likes {} :partner-views {}}))

(defonce !frame (atom nil))

(defn- feed-element [] (js/document.querySelector ".feed"))

(defn slots
  "The feed's slots for the loaded pieces: a partner slot after every
   `jump-after` pieces, and one at the end when there are partners."
  [{:keys [pieces partners site]}]
  (let [every (if (seq partners) (:jump-after site 6) 0)
        base (jump/slots (count pieces) every)
        partner-count (count (filter #(= :partner (first %)) base))]
    (if (and (seq partners) (seq base) (not= :partner (first (peek base))))
      (conj base [:partner partner-count])
      base)))

(defn visible
  "What the visitor can scroll through: the creator's pieces and the
   partner slots that have a piece, each with its slot."
  [state]
  (vec (keep (fn [slot] (when-let [shown (view/shown-slot state slot)] (assoc shown :slot slot)))
             (slots state))))

(defn- sync-videos!
  "The video of the current slot plays, with sound once the visitor
   asked for it; every other one is paused. `muted` is set as the
   property: the attribute only counts when the element is made."
  []
  (let [{:keys [current sound? paused?]} @!state]
    (doseq [^js video (array-seq (js/document.querySelectorAll "video[data-slot]"))]
      (let [mine? (= (str current) (.getAttribute video "data-slot"))]
        (set! (.-muted video) (not sound?))
        (if (and mine? (not paused?))
          (when (.-paused video)
            (-> (.play video) (.catch (fn [_] nil))))
          (when-not (.-paused video)
            (.pause video)))))))

(declare act!)

(defn- render!
  []
  (reset! !frame nil)
  (replicant/render (js/document.getElementById "app")
                    (view/page (assoc @!state :shown (visible @!state)))
                    {:alias-data {:dictionary (:dictionary @!state)}})
  (sync-videos!))

(defn- schedule-render!
  []
  (when-not @!frame
    (reset! !frame (js/requestAnimationFrame render!))))

(defn- own-domain [] (get-in @!state [:site :domain]))

(defn- partner-origin
  [domain]
  (or (some #(when (= domain (:domain %)) (:origin %)) (:partners @!state))
      (str "https://" domain)))

(defn- seen-key [domain] (str "creajump:seen:" domain))

(defn- mark-seen!
  [domain piece-id]
  (let [seen (vec (or (net/stored (seen-key domain)) []))]
    (when-not (some #{piece-id} seen)
      (net/store! (seen-key domain) (vec (take-last 500 (conj seen piece-id)))))))

(defn- partner-feed
  "A promise of a partner's feed, read once per page."
  [domain]
  (if-some [known (get-in @!state [:partner-feeds domain])]
    (js/Promise.resolve known)
    (.then (net/get-json (net/site-url (partner-origin domain) "/api/feed"))
           (fn [{:keys [ok body]}]
             (let [feed (if (and ok (map? body)) body {:pieces []})]
               (swap! !state assoc-in [:partner-feeds domain] feed)
               feed)))))

(defn- unseen-piece
  [domain feed taken]
  (let [seen (set (net/stored (seen-key domain)))]
    (or (first (remove #(or (seen (:id %)) (taken (:id %))) (:pieces feed)))
        (first (remove #(taken (:id %)) (:pieces feed))))))

(defn- fill-partner-slot!
  "Picks the partner for slot `n` by the give-back weights and one of
   its pieces this browser has not seen."
  [n]
  (when-not (get-in @!state [:partner-slots n])
    (let [{:keys [partners partner-slots]} @!state
          weights (jump/weights (map :domain partners) (into {} (map (juxt :domain :received)) partners))
          before (get-in partner-slots [(dec n) :domain])
          domain (jump/pick weights (js/Math.random) before)]
      (if (nil? domain)
        (swap! !state assoc-in [:partner-slots n] {:state :none})
        (do
          (swap! !state assoc-in [:partner-slots n] {:state :loading :domain domain})
          (.then (partner-feed domain)
                 (fn [feed]
                   (let [taken (set (keep (fn [[_ slot]] (when (= domain (:domain slot)) (get-in slot [:piece :id])))
                                          (:partner-slots @!state)))
                         piece (unseen-piece domain feed taken)]
                     (swap! !state assoc-in [:partner-slots n]
                            (if piece
                              {:state :ready :domain domain :site (:site feed) :piece piece}
                              {:state :none :domain domain}))))))))))

(defn- prepare-around!
  "Partner slots ahead of the current one get their piece before they
   are reached."
  []
  (let [state @!state
        all (slots state)
        here (:slot (get (visible state) (:current state)))
        from (max 0 (or (some (fn [[i slot]] (when (= slot here) i)) (map-indexed vector all)) 0))
        ahead (+ 2 (get-in state [:site :jump-after] 6))]
    (doseq [[kind n] (subvec all from (min (count all) (+ from ahead)))]
      (when (= :partner kind) (fill-partner-slot! n)))))

(defn- load-more!
  "The next page of pieces, when the visitor nears the end of what is
   loaded and the last page was full."
  []
  (let [{:keys [pieces more? loading-more?] :as state} @!state]
    (when (and more? (not loading-more?) (>= (:current state) (- (count (visible state)) 4)))
      (swap! !state assoc :loading-more? true)
      (.then (net/get-json (str "/api/feed?after=" (js/encodeURIComponent (:id (peek pieces)))))
             (fn [{:keys [ok body]}]
               (swap! !state (fn [s]
                               (cond-> (assoc s :loading-more? false)
                                 ok (-> (update :pieces into (:pieces body))
                                        (assoc :more? (= 50 (count (:pieces body)))))))))))))

(defn- slot-at
  [i]
  (get (visible @!state) i))

(defn- seen!
  "The slot `i` became the current one: counted once per page."
  [i]
  (when-let [{:keys [kind piece domain slot]} (slot-at i)]
    (when-not (contains? (:counted @!state) slot)
      (swap! !state update :counted (fnil conj #{}) slot)
      (if (= :own kind)
        (swap! !counts update-in [:views (:id piece)] (fnil inc 0))
        (do (mark-seen! domain (:id piece))
            (swap! !counts update-in [:partner-views domain (:id piece)] (fnil inc 0)))))))

(defn- flush-counts!
  "Sends what this visit counted: to this site the views and likes of
   its pieces and the partner the visitor came from, to each partner
   the views of its pieces seen here."
  []
  (let [{:keys [views likes partner-views returned]} @!counts
        from (.getItem js/sessionStorage "creajump:from")
        reported-from? (= "1" (.getItem js/sessionStorage "creajump:from-reported"))
        arrived (or returned (when-not reported-from? from))]
    (when (or (seq views) (seq likes) arrived)
      (net/beacon! "/api/visits" (cond-> {:views views :likes likes}
                                   arrived (assoc :from arrived)))
      (when from (.setItem js/sessionStorage "creajump:from-reported" "1")))
    (doseq [[domain counted] partner-views]
      (net/beacon! (net/site-url (partner-origin domain) "/api/visits") {:via (own-domain) :views counted}))
    (reset! !counts {:views {} :likes {} :partner-views {} :returned nil})))

(defn- go-to-partner!
  [domain path]
  (when domain
    ;; when the visitor comes back, that partner sent them back
    (.setItem js/sessionStorage "creajump:left-to" domain)
    (flush-counts!)
    (set! (.-href js/location) (str (partner-origin domain) path (if (str/includes? path "?") "&" "?")
                                    "from=" (js/encodeURIComponent (or (own-domain) ""))))))

(defn- end-target
  "Where the end of the feed leads: a partner by weight, not the one the
   visitor just came from when there is another. Drawn once per page
   view, so the end card can name it."
  [{:keys [partners from]}]
  (jump/pick (jump/weights (map :domain partners) (into {} (map (juxt :domain :received)) partners))
             (js/Math.random) from))

(def end-jump-delay
  "How long the end card shows where the visitor is going, in ms."
  900)

(defn- jump-at-end!
  "Past the last video the visitor goes on to a partner instead of
   meeting a dead end. Only once everything is loaded, and only if they
   are still at the end after a moment (they may scroll back up)."
  []
  (let [{:keys [current more? end-jump] :as state} @!state]
    (when (and end-jump (not more?) (= current (count (visible state))))
      (swap! !state assoc :arrived? false)
      (js/setTimeout (fn []
                       (when (= current (:current @!state))
                         (go-to-partner! end-jump "/")))
                     end-jump-delay))))

(defn- back-from-end!
  "Back from a partner, the browser may restore this page as it was
   left, at the end: show the last video again instead of jumping on."
  []
  (let [state @!state]
    (when (= (:current state) (count (visible state)))
      (when-let [^js el (feed-element)]
        (set! (.-scrollTop el) (* (dec (:current state)) (.-clientHeight el)))))))

(defn- current-from-scroll!
  []
  (when-let [^js el (feed-element)]
    (let [height (.-clientHeight el)
          i (if (pos? height) (js/Math.round (/ (.-scrollTop el) height)) 0)]
      (when (not= i (:current @!state))
        (swap! !state assoc :current i :paused? false)
        (seen! i)
        (prepare-around!)
        (load-more!)
        (jump-at-end!)))))

(defn- scroll-to!
  [i]
  (when-let [^js el (feed-element)]
    (.scrollTo el #js {:top (* i (.-clientHeight el)) :behavior "smooth"})))

(defn- jump-target
  "The partner a sideways swipe goes to: the one of the current slot,
   else the next one shown, else one by weight."
  []
  (let [{:keys [current partners] :as state} @!state
        ahead (drop current (visible state))]
    (or (some #(when (= :partner (:kind %)) (:domain %)) ahead)
        (jump/pick (jump/weights (map :domain partners) (into {} (map (juxt :domain :received)) partners))
                   (js/Math.random) nil))))

(defn- go-back!
  []
  (when-let [from (.getItem js/sessionStorage "creajump:from")]
    (flush-counts!)
    (if (and (seq (.-referrer js/document)) (> (.-length js/history) 1))
      (.back js/history)
      (set! (.-href js/location) (partner-origin from)))))

(defn- share!
  [piece-id]
  (let [url (str (.-origin js/location) "/p/" piece-id)]
    (if (.-share js/navigator)
      (-> (.share js/navigator #js {:url url}) (.catch (fn [_] nil)))
      (-> (.writeText (.-clipboard js/navigator) url)
          (.then (fn [_] (act! [:toast :copied])))
          (.catch (fn [_] nil))))))

(defn- load-comments!
  [piece-id]
  (swap! !state assoc :comments {:piece-id piece-id :loading? true :list []})
  (.then (net/get-json (str "/api/pieces/" piece-id "/comments"))
         (fn [{:keys [ok body]}]
           (when (= piece-id (get-in @!state [:comments :piece-id]))
             (swap! !state assoc :comments {:piece-id piece-id :list (if ok (:comments body) []) :failed? (not ok)})))))

(defn- turnstile-token
  []
  (when-let [^js input (js/document.querySelector "[name=cf-turnstile-response]")]
    (.-value input)))

(defn- reset-turnstile!
  []
  (when (.-turnstile js/window) (.reset (.-turnstile js/window))))

(defn- send-comment!
  [piece-id name draft token]
  (swap! !state assoc :posting? true :notice nil)
  (.then (net/post-json (str "/api/pieces/" piece-id "/comments")
                        {:name name :body draft :turnstile token})
         (fn [{:keys [ok body]}]
           (reset-turnstile!)
           (swap! !state assoc :posting? false)
           (cond
             (and ok (= "visible" (:status body)))
             (swap! !state (fn [s] (-> s (assoc :draft "")
                                       (update-in [:comments :list] conj body)
                                       (update :pieces (fn [ps] (mapv #(if (= piece-id (:id %)) (update % :comments inc) %) ps))))))
             ok (swap! !state assoc :draft "" :notice (if (= "held" (:status body)) :held :hidden))
             :else (swap! !state assoc :notice (or (:error body) :failed))))))

(defn- post-comment!
  "Sends the comment, but not before Turnstile has vouched for the
   visitor: without its token the site would hide the comment as a bot's."
  []
  (let [{:keys [comments name draft site]} @!state
        token (turnstile-token)]
    (net/store! "creajump:name" name)
    (if (and (:turnstile site) (empty? token))
      (swap! !state assoc :notice :verify)
      (send-comment! (:piece-id comments) name draft token))))

(defn- like!
  [kind id domain]
  (when-not (contains? (:liked @!state) id)
    (swap! !state update :liked conj id)
    (net/store! "creajump:liked" (vec (take-last 1000 (:liked @!state))))
    (if (= :own kind)
      (do (swap! !state update :pieces (fn [ps] (mapv #(if (= id (:id %)) (update % :likes inc) %) ps)))
          (net/post-json "/api/visits" {:likes {id 1}}))
      (net/post-json (net/site-url (partner-origin domain) "/api/visits") {:likes {id 1} :via (own-domain)}))))

(defn act!
  "Everything a visitor does, as data."
  [[kind & args]]
  (case kind
    :sound (swap! !state assoc :sound? true)
    :toggle-play (if (:sound? @!state)
                   (swap! !state update :paused? not)
                   (swap! !state assoc :sound? true))
    :like (apply like! args)
    :open-comments (do (swap! !state assoc :sheet :comments :notice nil) (load-comments! (first args)))
    :open (swap! !state assoc :sheet (first args) :notice nil :done? false)
    :close (swap! !state assoc :sheet nil :notice nil)
    :input (swap! !state assoc (first args) (second args))
    :post-comment (post-comment!)
    :report (.then (net/post-json (str "/api/comments/" (first args) "/report") {})
                   (fn [_] (act! [:toast :reported])))
    :follow (follow/follow! !state (get-in @!state [:site :push]))
    :unfollow (follow/unfollow! !state)
    :install (follow/install! !state)
    :share (share! (first args))
    :partner (go-to-partner! (first args) (or (second args) "/"))
    :jump (if-some [domain (jump-target)]
            (go-to-partner! domain "/")
            (act! [:toast :no-partners]))
    :back (go-back!)
    :next (scroll-to! (inc (:current @!state)))
    :previous (scroll-to! (max 0 (dec (:current @!state))))
    :toast (do (swap! !state assoc :toast (first args))
               (js/setTimeout #(swap! !state assoc :toast nil) 1800))
    (js/console.warn "unknown action" (pr-str kind))))

(defn- watch-gestures!
  "A sideways swipe jumps; up and down is the feed's own scrolling."
  []
  (let [start (atom nil)]
    (.addEventListener js/window "touchstart"
                       (fn [^js e]
                         (let [^js t (aget (.-touches e) 0)]
                           (reset! start [(.-clientX t) (.-clientY t) (js/Date.now)])))
                       #js {:passive true})
    (.addEventListener js/window "touchend"
                       (fn [^js e]
                         (when-let [[x y at] @start]
                           (let [^js t (aget (.-changedTouches e) 0)
                                 dx (- (.-clientX t) x)
                                 dy (- (.-clientY t) y)]
                             (reset! start nil)
                             (when (and (nil? (:sheet @!state))
                                        (> (js/Math.abs dx) 70)
                                        (> (js/Math.abs dx) (* 2 (js/Math.abs dy)))
                                        (< (- (js/Date.now) at) 800))
                               (act! (if (neg? dx) [:jump] [:back]))))))
                       #js {:passive true})
    (.addEventListener js/window "keydown"
                       (fn [^js e]
                         (when (and (nil? (:sheet @!state)) (not (.-repeat e)))
                           (case (.-key e)
                             "ArrowDown" (do (.preventDefault e) (act! [:next]))
                             "ArrowUp" (do (.preventDefault e) (act! [:previous]))
                             "ArrowRight" (act! [:jump])
                             "ArrowLeft" (act! [:back])
                             nil))))))

(defn- returned!
  "The visitor is back from a partner it jumped to (the back button or a
   swipe back): that partner sent a visitor."
  []
  (when-let [domain (.getItem js/sessionStorage "creajump:left-to")]
    (.removeItem js/sessionStorage "creajump:left-to")
    (swap! !counts assoc :returned domain)))

(defn- watch-leaving!
  []
  (.addEventListener js/document "visibilitychange"
                     (fn [] (when (= "hidden" (.-visibilityState js/document)) (flush-counts!))))
  (.addEventListener js/window "pagehide" flush-counts!)
  ;; a page the back button restores from the cache runs no code again
  (.addEventListener js/window "pageshow" (fn [^js e] (when (.-persisted e) (returned!) (back-from-end!)))))

(defn- arrival!
  "Where the visitor came from: kept for the session, taken out of the
   address."
  []
  (returned!)
  (when-let [from (net/param "from")]
    (when (re-matches #"[a-z0-9.-]{3,253}" from)
      (.setItem js/sessionStorage "creajump:from" from)
      (.removeItem js/sessionStorage "creajump:from-reported")
      (swap! !state assoc :arrived? true)))
  (net/drop-params! ["from"])
  (swap! !state assoc :from (.getItem js/sessionStorage "creajump:from")))

(defn- start-at!
  "A /p/<id> link opens at its piece."
  []
  (when-let [[_ piece-id] (re-matches #"/p/([^/]+)" (.-pathname js/location))]
    (when-let [index (first (keep-indexed (fn [i {:keys [kind piece]}]
                                            (when (and (= :own kind) (= piece-id (:id piece))) i))
                                          (visible @!state)))]
      (js/requestAnimationFrame
       (fn []
         (when-let [^js el (feed-element)]
           (set! (.-scrollTop el) (* index (.-clientHeight el))))
         (current-from-scroll!))))))

(defn- show-feed!
  [body]
  (swap! !state merge {:site (:site body) :pieces (:pieces body) :partners (:partners body)
                       :more? (= 50 (count (:pieces body))) :loaded? true})
  (swap! !state #(assoc % :end-jump (end-target %)))
  (when-let [n (not-empty (get-in body [:site :name]))] (set! (.-title js/document) n))
  (follow/start! !state (get-in body [:site :push]))
  (seen! 0)
  (prepare-around!)
  (start-at!)
  (when (:arrived? @!state)
    (js/setTimeout #(swap! !state assoc :arrived? false) 2600)))

(defn- load!
  "The feed and the visitor's language: their browser's if the page
   speaks it (asked for at once), else the site's."
  []
  (let [browser (languages/browser-code (i18n/browser-languages))
        early (when browser (i18n/fetch-words browser))]
    (.then (net/get-json "/api/feed")
           (fn [{:keys [ok body]}]
             (if ok
               (let [code (or browser (languages/pick [] (get-in body [:site :language])))]
                 (.then (or early (i18n/fetch-words code))
                        (fn [words]
                          (swap! !state merge (i18n/use! code words))
                          (show-feed! body))))
               (swap! !state assoc :loaded? true :failed? true))))))

(defn- with-event
  "An action from the view with `:event/value` in place of the value of
   the field the event came from."
  [action ^js dom-event]
  (mapv #(if (= :event/value %) (some-> dom-event .-target .-value) %) action))

(defn ^:export main
  []
  (replicant/set-dispatch!
   (fn [{:replicant/keys [dom-event]} action]
     (when (and dom-event (= "submit" (.-type dom-event))) (.preventDefault dom-event))
     (act! (with-event action dom-event))))
  (add-watch !state ::render (fn [_ _ _ _] (schedule-render!)))
  (arrival!)
  (swap! !state assoc :bookmark (follow/bookmark-hint))
  (follow/watch-install! !state)
  (watch-gestures!)
  (watch-leaving!)
  (render!)
  (.addEventListener js/document "scroll"
                     (fn [] (js/requestAnimationFrame current-from-scroll!))
                     #js {:capture true :passive true})
  (load!))

(defonce started (do (main) true))
