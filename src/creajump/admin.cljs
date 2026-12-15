(ns creajump.admin
  "The creator's page at /admin: post videos (from the phone too),
   change captions, look after comments and partners, see who follows,
   and the site's settings, in the creator's language. The admin token is its key: the setup gives the
   creator a link /admin#key=<token> once, the browser keeps it."
  (:require [clojure.string :as str]
            [creajump.admin.upload :as upload]
            [creajump.i18n :as i18n]
            [creajump.languages :as languages]
            [replicant.dom :as replicant]))

(defonce !state (atom {:tab :pieces :token nil :overview nil :comments nil :uploads [] :message nil
                       :language nil :dictionary i18n/english}))

(defn- t [k & [params]] (i18n/t (:dictionary @!state) k params))

(defn- token [] (:token @!state))

(defn- load-language!
  "The creator's language: their browser's if the page speaks it, else
   the site's setting."
  [site-language]
  (let [code (languages/pick (i18n/browser-languages) site-language)]
    (when (not= code (:language @!state))
      (.then (i18n/fetch-words code) (fn [words] (swap! !state merge (i18n/use! code words)))))))

(defn- fail! [^js e] (swap! !state assoc :message (.-message e)))

(defn- refresh!
  []
  (-> (upload/api (token) "GET" "overview" nil)
      (.then (fn [overview]
               (swap! !state assoc :overview overview :form (:settings overview))
               (load-language! (get-in overview [:settings :language]))))
      (.catch (fn [^js e]
                (if (re-find #"admin token" (.-message e))
                  (swap! !state assoc :token nil :message (t :admin/bad-key))
                  (fail! e))))))

(defn- load-comments!
  []
  (-> (upload/api (token) "GET" "comments" nil)
      (.then (fn [{:keys [comments]}] (swap! !state assoc :comments comments)))
      (.catch fail!)))

(defn- call!
  "An admin call, then the page read again."
  [method path body]
  (swap! !state assoc :message nil)
  (-> (upload/api (token) method path body)
      (.then (fn [_] (refresh!) (when (= :comments (:tab @!state)) (load-comments!))))
      (.catch fail!)))

(defn- upload-files!
  [^js files]
  (doseq [^js file (array-seq files)]
    (let [id (str (random-uuid))]
      (swap! !state update :uploads conj {:id id :name (.-name file) :progress 0})
      (-> (upload/publish! (token) file (get-in @!state [:captions id] "")
                           (fn [share] (swap! !state update :uploads (fn [us] (mapv #(if (= id (:id %)) (assoc % :progress share) %) us)))))
          (.then (fn [_]
                   (swap! !state update :uploads (fn [us] (vec (remove #(= id (:id %)) us))))
                   (refresh!)))
          (.catch (fn [^js e]
                    (swap! !state update :uploads (fn [us] (mapv #(if (= id (:id %)) (assoc % :error (.-message e)) %) us)))))))))

(defn- save-settings!
  []
  (let [{:keys [form overview]} @!state
        changed (into {} (filter (fn [[k v]] (not= v (get-in overview [:settings k])))) form)]
    (when (seq changed)
      (call! "POST" "settings" {:settings changed}))))

(defn act!
  [[kind & args]]
  (case kind
    :tab (do (swap! !state assoc :tab (first args) :message nil)
             (when (= :comments (first args)) (load-comments!)))
    :files (upload-files! (first args))
    :caption (let [[id text] args] (swap! !state assoc-in [:edits id] text))
    :save-caption (let [id (first args)] (call! "POST" (str "pieces/" id) {:caption (get-in @!state [:edits id])}))
    :remove-piece (when (js/confirm (t :admin/confirm-take-down)) (call! "DELETE" (str "pieces/" (first args)) nil))
    :comment (let [[id action] args] (call! "POST" (str "comments/" id "/" action) {}))
    :partner-input (swap! !state assoc :partner (first args))
    :offer (do (call! "POST" "partners" {:domain (or (first args) (:partner @!state))}) (swap! !state assoc :partner ""))
    :partner (let [[domain action] args] (call! "POST" (str "partners/" domain "/" action) {}))
    :form (let [[k v] args] (swap! !state assoc-in [:form k] v))
    :avatar (-> (upload/put-avatar! (token) (first args))
                (.then (fn [key] (call! "POST" "settings" {:settings {:avatar key}})))
                (.catch fail!))
    :save-settings (save-settings!)
    (js/console.warn "unknown action" (pr-str kind))))

(defn- piece-row
  [edits {:keys [id caption views likes comments poster-url video-url published-at]}]
  [:li.piece {:replicant/key id}
   [:a {:href video-url :target "_blank"} [:img {:src poster-url :alt ""}]]
   [:div.piece-body
    [:textarea {:rows 2 :value (get edits id caption) :on {:input [:caption id :event/value]}}]
    [:div.row
     [:span.muted [i18n/k :admin/stats {:views views :likes likes :comments comments :date (subs (or published-at "") 0 10)}]]
     (when (and (contains? edits id) (not= caption (get edits id)))
       [:button.small {:on {:click [:save-caption id]}} [i18n/k :admin/save-caption]])
     [:a.small {:href (str "/p/" id) :target "_blank"} [i18n/k :admin/open]]
     [:button.small.danger {:on {:click [:remove-piece id]}} [i18n/k :admin/take-down]]]]])

(defn- pieces-tab
  [{:keys [overview uploads edits]}]
  [:div
   [:label.upload
    [:input {:type "file" :accept "video/mp4,video/quicktime,video/webm" :multiple true
             :on {:change [:files :event/files]}}]
    [:span [i18n/k :admin/post-videos]]]
   [:p.muted [i18n/k :admin/formats]]
   (when (seq uploads)
     [:ul.uploads
      (for [{:keys [id name progress error]} uploads]
        [:li {:replicant/key id} name " " (if error [:span.error error] (str (js/Math.round (* 100 progress)) " %"))])])
   [:ul.pieces (map #(piece-row edits %) (:pieces overview))]])

(def statuses {"visible" :admin/visible "held" :admin/held "hidden" :admin/hidden})

(defn- comments-tab
  [{:keys [comments]}]
  [:div
   (if (empty? comments)
     [:p.muted [i18n/k :admin/no-comments]]
     [:ul.comments
      (for [{:keys [id name body status reason reports at piece_id]} comments]
        [:li {:replicant/key id :class status}
         [:div [:strong name] " " [:span.muted (if-let [k (statuses status)] [i18n/k k] status)
                                   (when reason (str " (" reason ")"))
                                   (when (pos? reports) (list " · " [i18n/k :admin/reports {:n reports}]))
                                   " · " (subs at 0 16)]]
         [:p body]
         [:div.row
          (when (not= "visible" status) [:button.small {:on {:click [:comment id "show"]}} [i18n/k :admin/show]])
          (when (not= "hidden" status) [:button.small {:on {:click [:comment id "hide"]}} [i18n/k :admin/hide]])
          [:button.small.danger {:on {:click [:comment id "erase"]}} [i18n/k :admin/erase]]
          [:a.small {:href (str "/p/" piece_id) :target "_blank"} [i18n/k :admin/video]]]])])])

(def partner-states
  {"connected" :admin/connected "offered" :admin/offered "received" :admin/received "declined" :admin/declined})

(defn- partners-tab
  [{:keys [overview partner dictionary]}]
  [:div
   [:p [i18n/k :admin/partners-intro {:n (get-in overview [:settings :jump-after])}]]
   [:form.row {:on {:submit [:offer]}}
    [:input {:placeholder "partner.example.com" :value (or partner "") :on {:input [:partner-input :event/value]}}]
    [:button.small {:type "submit"} [i18n/k :admin/ask-partner]]]
   [:ul.partners
    (for [{:keys [domain state name received]} (:partners overview)]
      [:li {:replicant/key domain}
       [:div [:a {:href (str "https://" domain) :target "_blank"} (or name domain)] " "
        [:span.muted [i18n/k :admin/sent-you {:domain domain :n received
                                               :state (if-let [k (partner-states state)] (i18n/t dictionary k) state)}]]]
       [:div.row
        (when (= "received" state) [:button.small {:on {:click [:offer domain]}} [i18n/k :admin/accept]])
        (when (= "received" state) [:button.small {:on {:click [:partner domain "decline"]}} [i18n/k :admin/decline]])
        (when (#{"connected" "offered"} state) [:button.small.danger {:on {:click [:partner domain "remove"]}} [i18n/k :admin/end]])]])]])

(defn- followers-tab
  [{:keys [overview]}]
  [:div
   [:p [:strong [i18n/k :admin/followers {:n (:followers overview 0)}]]]
   (if (:push overview)
     [:p [i18n/k :admin/followers-push]]
     [:p.error [i18n/k :admin/followers-off]])
   [:p.muted [i18n/k :admin/followers-what]]])

(defn- field
  [form k label & [attrs]]
  [:label.field [:span [i18n/k label]]
   [:input (merge {:value (str (get form k "")) :on {:input [:form k :event/value]}} attrs)]])

(defn- settings-tab
  [{:keys [form overview]}]
  [:form.settings {:on {:submit [:save-settings]}}
   (field form :name :admin/name)
   (field form :handle :admin/handle)
   [:label.field [:span [i18n/k :admin/bio]]
    [:textarea {:rows 3 :value (or (:bio form) "") :on {:input [:form :bio :event/value]}}]]
   [:label.field [:span [i18n/k :admin/picture]]
    [:input {:type "file" :accept "image/jpeg,image/png,image/webp" :on {:change [:avatar :event/file]}}]]
   (field form :domain :admin/domain {:placeholder "example.com"})
   [:label.field [:span [i18n/k :admin/language]]
    [:select {:on {:change [:form :language :event/value]}}
     (for [{:keys [code name]} languages/languages]
       [:option {:value code :selected (= code (:language form))} name])]]
   [:label.field [:span [i18n/k :admin/accent]]
    [:input {:type "color" :value (if (seq (:accent form)) (:accent form) "#ff2d55")
             :on {:input [:form :accent :event/value]}}]]
   [:label.field [:span [i18n/k :admin/jump-after]]
    [:input {:type "number" :min 1 :max 50 :value (str (:jump-after form))
             :on {:input [:form :jump-after :event/number]}}]]
   [:label.check
    [:input {:type "checkbox" :checked (boolean (:comments-open form)) :on {:change [:form :comments-open :event/checked]}}]
    " " [i18n/k :admin/comments-open]]
   [:button.primary {:type "submit"} [i18n/k :admin/save]]
   [:div.setup
    [:h3 [i18n/k :admin/setup]]
    [:p [i18n/k (if (:turnstile overview) :admin/turnstile-on :admin/turnstile-off)]]
    [:p [i18n/k (if (:push overview) :admin/push-on :admin/push-off)]]
    [:p (if (:media-origin overview)
          [i18n/k :admin/media-on {:origin (:media-origin overview)}]
          [i18n/k :admin/media-off])]]])

(def tabs [[:pieces :admin/tab-videos] [:comments :admin/tab-comments] [:partners :admin/tab-partners]
           [:followers :admin/tab-followers] [:settings :admin/tab-settings]])

(defn- view
  [{:keys [token tab overview message] :as state}]
  [:main.admin
   (if-not token
     [:div.login
      [:h1 [i18n/k :admin/title]]
      [:p [i18n/k :admin/login]]
      (when message [:p.error message])]
     [:div
      [:header
       [:h1 (or (not-empty (get-in overview [:settings :name])) (:domain overview) [i18n/k :admin/title])]
       [:a.small {:href "/" :target "_blank"} [i18n/k :admin/view-site]]]
      [:nav (for [[k label] tabs]
              [:button {:class (when (= k tab) "active") :on {:click [:tab k]}} [i18n/k label]])]
      (when message [:p.error message])
      (case tab
        :pieces (pieces-tab state)
        :comments (comments-tab state)
        :partners (partners-tab state)
        :followers (followers-tab state)
        :settings (settings-tab state))])])

(defn- render! []
  (replicant/render (js/document.getElementById "app") (view @!state)
                    {:alias-data {:dictionary (:dictionary @!state)}}))

(defn- event-value
  [k ^js e]
  (let [^js target (some-> e .-target)]
    (case k
      :event/value (.-value target)
      :event/number (js/parseInt (.-value target) 10)
      :event/checked (.-checked target)
      :event/files (.-files target)
      :event/file (aget (.-files target) 0)
      k)))

(defn ^:export main
  []
  (replicant/set-dispatch!
   (fn [{:replicant/keys [dom-event]} action]
     (when (and dom-event (= "submit" (.-type dom-event))) (.preventDefault dom-event))
     (act! (mapv #(if (and (keyword? %) (= "event" (namespace %))) (event-value % dom-event) %) action))))
  (add-watch !state ::render (fn [_ _ _ _] (render!)))
  (let [hash (.-hash js/location)
        [_ key] (re-matches #"#key=(.+)" hash)]
    (when key
      (.setItem js/localStorage "creajump:admin" key)
      (.replaceState js/history nil "" "/admin"))
    (swap! !state assoc :token (or key (.getItem js/localStorage "creajump:admin"))))
  (load-language! nil)
  (render!)
  (when (token) (refresh!)))

(defonce started (do (main) true))
