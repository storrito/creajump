(ns creajump.client.view
  "The feed page as hiccup: one full-screen slot per piece, the controls
   on the right, the sheets for comments and following. Pure: state
   in, hiccup out; actions are data (`creajump.client/act!`)."
  (:require [clojure.string :as str]
            [creajump.client.words :as words]))

(def storrito-link
  "The small credit under the controls. A creator may take it out."
  "https://storrito.com/?ref=creajump")

(def ^:private icons
  {:heart [:path {:d "M12 21s-7.5-4.6-9.6-9.2C.9 8.5 3 5 6.4 5c2.1 0 3.5 1.2 4.3 2.4h2.6C14.1 6.2 15.5 5 17.6 5 21 5 23.1 8.5 21.6 11.8 19.5 16.4 12 21 12 21z"}]
   :comment [:path {:d "M4 5h16a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H9l-4.5 3.5V17H4a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z"}]
   :share [:path {:d "M14 4l7 7-7 7v-4c-5 0-8.5 1.5-11 5 1-5 4-10 11-11V4z"}]
   :plus [:path {:d "M12 5v14M5 12h14" :stroke "currentColor" :stroke-width "2.5" :fill "none" :stroke-linecap "round"}]
   :up [:path {:d "M6 15l6-6 6 6" :stroke "currentColor" :stroke-width "2.4" :fill "none" :stroke-linecap "round" :stroke-linejoin "round"}]
   :left [:path {:d "M15 6l-6 6 6 6" :stroke "currentColor" :stroke-width "2.4" :fill "none" :stroke-linecap "round" :stroke-linejoin "round"}]
   :right [:path {:d "M9 6l6 6-6 6" :stroke "currentColor" :stroke-width "2.4" :fill "none" :stroke-linecap "round" :stroke-linejoin "round"}]
   :down [:path {:d "M6 9l6 6 6-6" :stroke "currentColor" :stroke-width "2.4" :fill "none" :stroke-linecap "round" :stroke-linejoin "round"}]
   :sound [:path {:d "M4 9h4l5-4v14l-5-4H4zM16 8.5a5 5 0 0 1 0 7M18.5 6a8.5 8.5 0 0 1 0 12" :stroke "currentColor" :stroke-width "2" :fill "none"}]})

(defn- icon
  [k]
  [:svg.icon {:viewBox "0 0 24 24" :aria-hidden "true"} (get icons k)])

(defn- count-text
  [n]
  (cond
    (>= n 1000000) (str (/ (js/Math.round (/ n 100000)) 10) "M")
    (>= n 1000) (str (/ (js/Math.round (/ n 100)) 10) "K")
    :else (str n)))

(defn- avatar
  [site]
  (if-let [src (:avatar site)]
    [:img.avatar {:src src :alt ""}]
    [:span.avatar.letter (str/upper-case (subs (or (not-empty (:name site)) (:domain site) "?") 0 1))]))

(defn- controls
  "The column on the right: who, like, comments, share, and the credit
   at its foot."
  [{:keys [language liked follow]} {:keys [kind piece site domain]}]
  (let [t #(words/t language %)
        own? (= :own kind)
        liked? (contains? liked (:id piece))]
    [:div.controls
     (if own?
       [:button.who {:on {:click [:open :follow]} :aria-label (t :follow)}
        (avatar site) (when-not (= :on follow) [:span.follow (icon :plus)])]
       [:button.who {:on {:click [:partner domain "/"]} :aria-label (str (t :visit) " " domain)}
        (avatar site)])
     [:button.control {:class (when liked? "liked") :on {:click [:like kind (:id piece) domain]} :aria-label (t :like)}
      (icon :heart) [:span (count-text (+ (:likes piece 0) (if (and liked? (not own?)) 1 0)))]]
     (if own?
       [:button.control {:on {:click [:open-comments (:id piece)]} :aria-label (t :comments)}
        (icon :comment) [:span (count-text (:comments piece 0))]]
       [:button.control {:on {:click [:partner domain (str "/p/" (:id piece))]} :aria-label (t :comment-elsewhere)}
        (icon :comment) [:span (count-text (:comments piece 0))]])
     (when own?
       [:button.control {:on {:click [:share (:id piece)]} :aria-label (t :share)}
        (icon :share) [:span (t :share)]])
     [:a.credit {:href storrito-link :target "_blank" :rel "noopener"} "storrito"]]))

(defn- video
  [i piece near?]
  (if near?
    [:video.media {:replicant/key (:id piece)
                   :data-slot (str i)
                   :src (get-in piece [:video :url])
                   :poster (:poster piece)
                   :playsinline true
                   :loop true
                   :muted true
                   :preload "auto"
                   :on {:click [:toggle-play]}}]
    [:div.media.poster {:style {:background-image (when (:poster piece) (str "url(\"" (:poster piece) "\")"))}}]))

(defn- caption
  [{:keys [language]} {:keys [kind site domain piece]}]
  [:div.caption
   (if (= :own kind)
     [:strong (if (seq (:handle site)) (str "@" (:handle site)) (or (not-empty (:name site)) (:domain site)))]
     [:button.partner-name {:on {:click [:partner domain "/"]}}
      [:span.badge (words/t language :from-partner)]
      [:strong (or (not-empty (:name site)) domain)] [:span.domain (str " · " domain " →")]])
   (when (seq (:caption piece)) [:p (:caption piece)])])

(defn- slot-view
  [state i {:keys [piece] :as shown}]
  (let [near? (<= (js/Math.abs (- i (:current state))) 1)]
    [:section.slot {:replicant/key (str "slot-" i)}
     (video i piece near?)
     (when (and (= i (:current state)) (not (:sound? state)))
       [:button.sound {:on {:click [:sound]}} (icon :sound) (words/t (:language state) :tap-for-sound)])
     (when (and (= i (:current state)) (:paused? state))
       [:div.paused "❚❚"])
     (caption state shown)
     (controls state shown)
     (when (= :partner (:kind shown))
       [:div.hint (words/t (:language state) :swipe-left)])]))

(defn shown-slot
  "What a slot shows: one of the creator's pieces or a partner's, with
   whose it is. nil for a partner slot without a piece."
  [{:keys [pieces site partner-slots]} [kind n]]
  (case kind
    :own {:kind :own :piece (nth pieces n) :site site}
    :partner (let [{:keys [state domain piece] partner-site :site} (get partner-slots n)]
               (when (= :ready state)
                 {:kind :partner :piece piece :site partner-site :domain domain}))))

(defn- legal-links
  "The legal notice and privacy policy, near every form that takes
   personal data, and at the end of the feed."
  [language]
  [:p.legal [:a {:href "/imprint"} (words/t language :imprint)] " · "
   [:a {:href "/privacy"} (words/t language :privacy)]])

(defn- end-card
  [{:keys [language site]}]
  [:section.slot.end {:replicant/key "end"}
   [:div.end-text
    (avatar site)
    [:p (words/t language :end)]
    [:button.primary {:on {:click [:open :follow]}} (words/t language :follow)]
    (legal-links language)]])

(defn- back-bar
  [{:keys [from language]}]
  (when from
    [:button.back {:on {:click [:back]}} (str "← " (words/t language :back-to) " " from)]))

(defn- comment-item
  [language {:keys [id name body]}]
  [:li.comment {:replicant/key id}
   [:strong name]
   [:p body]
   [:button.link {:on {:click [:report id]}} (words/t language :report)]])

(defn- notice-text
  [language notice]
  (cond
    (keyword? notice) (words/t language notice)
    (string? notice) notice))

(defn- turnstile
  [site-key]
  (when site-key
    [:div.cf-turnstile {:replicant/key "turnstile"
                        :data-sitekey site-key
                        :replicant/on-mount
                        (fn [{:replicant/keys [node]}]
                          (let [render #(when (.-turnstile js/window)
                                          (.render (.-turnstile js/window) node #js {:sitekey site-key}))]
                            (if (.-turnstile js/window)
                              (render)
                              (let [script (js/document.createElement "script")]
                                (set! (.-src script) "https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit")
                                (set! (.-async script) true)
                                (set! (.-onload script) render)
                                (.appendChild js/document.head script)))))}]))

(defn- comments-sheet
  [{:keys [language comments name draft posting? notice site]}]
  (let [t #(words/t language %)]
    [:div.sheet-body
     [:h2 (t :comments)]
     (cond
       (:loading? comments) [:p.muted "…"]
       (empty? (:list comments)) [:p.muted (t :no-comments)]
       :else [:ul.comments (map #(comment-item language %) (:list comments))])
     (if (:comments-open site)
       [:form.comment-form {:on {:submit [:post-comment]}}
        [:input {:name "name" :placeholder (t :name) :maxlength 40 :required true :value name
                 :autocomplete "nickname" :on {:input [:input :name :event/value]}}]
        [:textarea {:name "body" :placeholder (t :comment) :maxlength 500 :required true :rows 2 :value (or draft "")
                    :on {:input [:input :draft :event/value]}}]
        (turnstile (:turnstile site))
        [:button.primary {:type "submit" :disabled posting?} (t :post)]
        (when notice [:p.notice (notice-text language notice)])]
       [:p.muted (t :closed)])
     (legal-links language)]))

(defn- follow-part
  "Notifications of new videos, as far as this browser can."
  [{:keys [language follow]}]
  (let [t #(words/t language %)]
    (when (not= :unset follow)
      [:div.follow-part
       [:h2 (t :follow-title)]
       (case follow
         (:off :busy) (list [:button.primary {:replicant/key "follow" :on {:click [:follow]} :disabled (= :busy follow)} (t :follow)]
                            [:p.muted {:replicant/key "note"} (t :follow-note)])
         :on (list [:p.notice {:replicant/key "following"} (t :following)]
                   [:button.link {:replicant/key "unfollow" :on {:click [:unfollow]}} (t :unfollow)])
         :blocked [:p.muted (t :blocked)]
         :home-screen [:p (t :home-screen)]
         [:p.muted (t :no-push)])])))

(defn- keep-part
  "Coming back without notifications: the home screen or a bookmark."
  [{:keys [language follow installable? bookmark]}]
  (let [t #(words/t language %)]
    (when (and (or installable? bookmark) (not= :home-screen follow))
      [:div.keep-part
       [:h2 (t :keep-title)]
       (if installable?
         [:button.secondary {:on {:click [:install]}} (t :add-to-home)]
         [:p.muted (t bookmark)])])))

(defn- follow-sheet
  [{:keys [language notice site] :as state}]
  [:div.sheet-body
   [:div.about (avatar site)
    [:div [:strong (or (not-empty (:name site)) (:domain site))]
     (when (seq (:bio site)) [:p (:bio site)])]]
   (follow-part state)
   (when notice [:p.notice (notice-text language notice)])
   (keep-part state)
   (legal-links language)])

(defn- sheet
  [{:keys [sheet] :as state}]
  (when sheet
    [:div.sheet-layer
     [:button.scrim {:on {:click [:close]} :aria-label (words/t (:language state) :close)}]
     [:div.sheet {:role "dialog"}
      [:button.close {:on {:click [:close]} :aria-label (words/t (:language state) :close)} "×"]
      (case sheet
        :comments (comments-sheet state)
        :follow (follow-sheet state)
        nil)]]))

(defn- nav-button
  [kind action label disabled?]
  [:button.nav-button {:replicant/key (name kind) :class (str "nav-" (name kind)) :on {:click [action]}
                       :disabled disabled? :aria-label label :title label}
   (icon kind)])

(defn- nav
  "The buttons a swipe stands for, shown where there is a mouse: up and
   down move through the videos (as in nchat's review feed), right jumps
   to a partner, left goes back to the site the visitor came from."
  [{:keys [current shown language partners from]}]
  (let [t #(words/t language %)
        i (or current 0)]
    [:nav.nav {:replicant/key "nav" :aria-label (t :nav)}
     (nav-button :up :previous (t :previous) (<= i 0))
     (nav-button :down :next (t :next) (>= i (count shown)))
     (when from (nav-button :left :back (str (t :back-to) " " from) false))
     (when (seq partners) (nav-button :right :jump (t :next-creator) false))]))

(defn page
  "The page; `shown` is what each visible slot shows, from
   `creajump.client/visible`."
  [{:keys [loaded? failed? pieces shown toast] :as state}]
  (let [state (assoc state :language (get-in state [:site :language] "en"))]
    [:main.app
     (back-bar state)
     (cond
       (not loaded?) [:div.loading]
       failed? [:div.message (words/t (:language state) :failed)]
       (empty? pieces) [:div.message (words/t (:language state) :empty)]
       :else (list [:div.feed {:replicant/key "feed"}
                    (concat
                     (map-indexed (fn [i s] (slot-view state i s)) shown)
                     [(end-card state)])]
                   (nav state)))
     (sheet state)
     (when toast [:div.toast (words/t (:language state) toast)])]))
