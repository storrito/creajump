(ns creajump.admin
  "The creator's page at /admin: post videos (from the phone too),
   change captions, look after comments, partners and subscribers, and
   the site's settings. The admin token is its key: the setup gives the
   creator a link /admin#key=<token> once, the browser keeps it."
  (:require [clojure.string :as str]
            [creajump.admin.upload :as upload]
            [creajump.settings :as settings]
            [replicant.dom :as replicant]))

(defonce !state (atom {:tab :pieces :token nil :overview nil :comments nil :uploads [] :message nil}))

(defn- token [] (:token @!state))

(defn- fail! [^js e] (swap! !state assoc :message (.-message e)))

(defn- refresh!
  []
  (-> (upload/api (token) "GET" "overview" nil)
      (.then (fn [overview] (swap! !state assoc :overview overview :form (:settings overview))))
      (.catch (fn [^js e]
                (if (re-find #"admin token" (.-message e))
                  (swap! !state assoc :token nil :message "That key did not work. Open the admin link again.")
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

(defn- download-subscribers!
  []
  (-> (js/fetch "/admin/api/subscribers" #js {:headers #js {"authorization" (str "Bearer " (token))}})
      (.then (fn [^js r] (.blob r)))
      (.then (fn [blob]
               (let [a (js/document.createElement "a")]
                 (set! (.-href a) (js/URL.createObjectURL blob))
                 (set! (.-download a) "subscribers.csv")
                 (.click a))))
      (.catch fail!)))

(defn act!
  [[kind & args]]
  (case kind
    :tab (do (swap! !state assoc :tab (first args) :message nil)
             (when (= :comments (first args)) (load-comments!)))
    :files (upload-files! (first args))
    :caption (let [[id text] args] (swap! !state assoc-in [:edits id] text))
    :save-caption (let [id (first args)] (call! "POST" (str "pieces/" id) {:caption (get-in @!state [:edits id])}))
    :remove-piece (when (js/confirm "Take this video down? Its files are deleted.") (call! "DELETE" (str "pieces/" (first args)) nil))
    :comment (let [[id action] args] (call! "POST" (str "comments/" id "/" action) {}))
    :partner-input (swap! !state assoc :partner (first args))
    :offer (do (call! "POST" "partners" {:domain (or (first args) (:partner @!state))}) (swap! !state assoc :partner ""))
    :partner (let [[domain action] args] (call! "POST" (str "partners/" domain "/" action) {}))
    :form (let [[k v] args] (swap! !state assoc-in [:form k] v))
    :avatar (-> (upload/put-image! (token) (first args))
                (.then (fn [key] (call! "POST" "settings" {:settings {:avatar key}})))
                (.catch fail!))
    :save-settings (save-settings!)
    :subscribers (download-subscribers!)
    (js/console.warn "unknown action" (pr-str kind))))

(defn- piece-row
  [edits {:keys [id caption views likes comments poster-url video-url published-at]}]
  [:li.piece {:replicant/key id}
   [:a {:href video-url :target "_blank"} [:img {:src poster-url :alt ""}]]
   [:div.piece-body
    [:textarea {:rows 2 :value (get edits id caption) :on {:input [:caption id :event/value]}}]
    [:div.row
     [:span.muted (str views " views · " likes " likes · " comments " comments · " (subs (or published-at "") 0 10))]
     (when (and (contains? edits id) (not= caption (get edits id)))
       [:button.small {:on {:click [:save-caption id]}} "Save caption"])
     [:a.small {:href (str "/p/" id) :target "_blank"} "Open"]
     [:button.small.danger {:on {:click [:remove-piece id]}} "Take down"]]]])

(defn- pieces-tab
  [{:keys [overview uploads edits]}]
  [:div
   [:label.upload
    [:input {:type "file" :accept "video/mp4,video/quicktime,video/webm" :multiple true
             :on {:change [:files :event/files]}}]
    [:span "Post videos"]]
   [:p.muted "MP4 (H.264) plays everywhere. A caption can be added after the upload."]
   (when (seq uploads)
     [:ul.uploads
      (for [{:keys [id name progress error]} uploads]
        [:li {:replicant/key id} name " " (if error [:span.error error] (str (js/Math.round (* 100 progress)) " %"))])])
   [:ul.pieces (map #(piece-row edits %) (:pieces overview))]])

(def statuses {"visible" "Visible" "held" "Waiting for you" "hidden" "Hidden"})

(defn- comments-tab
  [{:keys [comments]}]
  [:div
   (if (empty? comments)
     [:p.muted "No comments yet."]
     [:ul.comments
      (for [{:keys [id name body status reason reports at piece_id]} comments]
        [:li {:replicant/key id :class status}
         [:div [:strong name] " " [:span.muted (str (get statuses status status)
                                                    (when reason (str " (" reason ")"))
                                                    (when (pos? reports) (str " · " reports " reports"))
                                                    " · " (subs at 0 16))]]
         [:p body]
         [:div.row
          (when (not= "visible" status) [:button.small {:on {:click [:comment id "show"]}} "Show"])
          (when (not= "hidden" status) [:button.small {:on {:click [:comment id "hide"]}} "Hide"])
          [:button.small.danger {:on {:click [:comment id "erase"]}} "Erase"]
          [:a.small {:href (str "/p/" piece_id) :target "_blank"} "Video"]]])])])

(def partner-states
  {"connected" "Connected" "offered" "You asked, waiting for them" "received" "They ask to partner" "declined" "Declined"})

(defn- partners-tab
  [{:keys [overview partner]}]
  [:div
   [:p "Partners show each other's videos. A visitor sees one of theirs after every "
    (get-in overview [:settings :jump-after]) " of yours, and swipes left to visit them. "
    "Each partner is shown as often as it sends visitors back."]
   [:form.row {:on {:submit [:offer]}}
    [:input {:placeholder "partner.example.com" :value (or partner "") :on {:input [:partner-input :event/value]}}]
    [:button.small {:type "submit"} "Ask to partner"]]
   [:ul.partners
    (for [{:keys [domain state name received]} (:partners overview)]
      [:li {:replicant/key domain}
       [:div [:a {:href (str "https://" domain) :target "_blank"} (or name domain)] " "
        [:span.muted (str domain " · " (get partner-states state state) " · sent you " received)]]
       [:div.row
        (when (= "received" state) [:button.small {:on {:click [:offer domain]}} "Accept"])
        (when (= "received" state) [:button.small {:on {:click [:partner domain "decline"]}} "Decline"])
        (when (#{"connected" "offered"} state) [:button.small.danger {:on {:click [:partner domain "remove"]}} "End"])]])]])

(defn- subscribers-tab
  [{:keys [overview]}]
  (let [{:keys [confirmed requested]} (:subscribers overview)]
    [:div
     [:p [:strong confirmed] " confirmed subscribers, " requested " waiting for their confirmation."]
     (when-not (:mail overview)
       [:p.error "Subscribing is off: the site has no sender address (MAIL_FROM). Ask Claude to set up email sending."])
     [:p "To write to them, export the list into a newsletter tool. Every row has the person's own leave link: put it into every mail."]
     [:button.small {:on {:click [:subscribers]}} "Download CSV"]]))

(defn- field
  [form k label & [attrs]]
  [:label.field [:span label]
   [:input (merge {:value (str (get form k "")) :on {:input [:form k :event/value]}} attrs)]])

(defn- settings-tab
  [{:keys [form overview]}]
  [:form.settings {:on {:submit [:save-settings]}}
   (field form :name "Name")
   (field form :handle "Handle, without @")
   [:label.field [:span "About you"]
    [:textarea {:rows 3 :value (or (:bio form) "") :on {:input [:form :bio :event/value]}}]]
   [:label.field [:span "Picture"]
    [:input {:type "file" :accept "image/jpeg,image/png,image/webp" :on {:change [:avatar :event/file]}}]]
   (field form :domain "The site's domain" {:placeholder "example.com"})
   [:label.field [:span "Language of the page"]
    [:select {:on {:change [:form :language :event/value]}}
     (for [l (sort settings/languages)]
       [:option {:value l :selected (= l (:language form))} l])]]
   [:label.field [:span "A partner's video after how many of yours"]
    [:input {:type "number" :min 1 :max 50 :value (str (:jump-after form))
             :on {:input [:form :jump-after :event/number]}}]]
   [:label.check
    [:input {:type "checkbox" :checked (boolean (:comments-open form)) :on {:change [:form :comments-open :event/checked]}}]
    " Comments open"]
   [:button.primary {:type "submit"} "Save"]
   [:div.setup
    [:h3 "Set up"]
    [:p (if (:turnstile overview) "✓ Turnstile checks comments for bots." "✗ No Turnstile: every comment waits for you.")]
    [:p (if (:mail overview) "✓ Email sending is set up." "✗ No email sending: subscribing is off.")]
    [:p (if (:media-origin overview) (str "✓ Videos come from " (:media-origin overview) ".")
            "✗ Videos come through the Worker: fine to start, a media domain is cheaper when busy.")]]])

(def tabs [[:pieces "Videos"] [:comments "Comments"] [:partners "Partners"] [:subscribers "Subscribers"] [:settings "Settings"]])

(defn- view
  [{:keys [token tab overview message] :as state}]
  [:main.admin
   (if-not token
     [:div.login
      [:h1 "Admin"]
      [:p "Open the admin link Claude gave you (it ends in #key=…). It is the key to this page: keep it to yourself."]
      (when message [:p.error message])]
     [:div
      [:header
       [:h1 (or (not-empty (get-in overview [:settings :name])) (:domain overview) "Admin")]
       [:a.small {:href "/" :target "_blank"} "View site"]]
      [:nav (for [[k label] tabs]
              [:button {:class (when (= k tab) "active") :on {:click [:tab k]}} label])]
      (when message [:p.error message])
      (case tab
        :pieces (pieces-tab state)
        :comments (comments-tab state)
        :partners (partners-tab state)
        :subscribers (subscribers-tab state)
        :settings (settings-tab state))])])

(defn- render! []
  (replicant/render (js/document.getElementById "app") (view @!state)))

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
  (render!)
  (when (token) (refresh!)))

(defonce started (do (main) true))
