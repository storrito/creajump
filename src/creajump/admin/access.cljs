(ns creajump.admin.access
  "What the admin page shows about logging in: the login, the welcome
   page of an invite, the offers after a login (a passkey on this device
   too, the page on the home screen) and the team tab. Views only: the
   actions are `creajump.admin/act!`."
  (:require ["uqr" :as uqr]
            [creajump.admin.passkey :as passkey]
            [creajump.i18n :as i18n]))

(defn- qr
  "A QR code of `text` to scan with a phone's camera."
  [text]
  [:div.qr {:innerHTML (uqr/renderSVG text #js {:border 2 :whiteColor "#fff" :blackColor "#111"})}])

(defn- date [ms] (when ms (.toLocaleDateString (js/Date. ms))))

(defn- time-of [ms] (when ms (.toLocaleString (js/Date. ms) js/undefined #js {:dateStyle "medium" :timeStyle "short"})))

(defn- role-word [role] [i18n/k (if (= "owner" role) :admin/role-owner :admin/role-publisher)])

(defn login
  [{:keys [message busy?]}]
  [:div.login
   [:h1 (.-hostname js/location)]
   [:p [i18n/k :admin/login]]
   (if (passkey/supported?)
     [:button.primary {:disabled busy? :on {:click [:log-in]}} [i18n/k :admin/log-in]]
     [:p.error [i18n/k :admin/no-passkeys]])
   (when message [:p.error message])
   [:p.muted [i18n/k :admin/login-phone]]
   [:p.muted [i18n/k :admin/lost]]])

(defn welcome
  "The page an invite link opens."
  [{:keys [invite message busy?]}]
  (let [{:keys [info error link]} invite]
    [:div.login.welcome
     (cond
       error [:p.error [i18n/k :admin/invite-gone]]
       (nil? info) [:p.muted "…"]
       :else
       (list
        [:h1 [i18n/k :admin/welcome {:name (:name info)}]]
        [:p (if (:member? info)
              [i18n/k :admin/invited-again {:site (:site info)}]
              [i18n/k (if (= "owner" (:role info)) :admin/invited-owner :admin/invited-publisher) {:site (:site info)}])]
        [:p [i18n/k :admin/passkey-what]]
        (cond
          (not (passkey/supported?)) [:p.error [i18n/k :admin/no-passkeys]]
          (passkey/phone?) [:button.primary {:disabled busy? :on {:click [:register]}} [i18n/k :admin/create-passkey]]
          :else (list [:p [:strong [i18n/k :admin/scan]]]
                      (qr link)
                      [:button.small {:disabled busy? :on {:click [:register]}} [i18n/k :admin/or-here]]))
        (when message [:p.error message])))]))

(defn offers
  "After a login: a passkey on this device too, and the page on the
   home screen."
  [{:keys [offer-device? home-tip? install busy?]}]
  (list
   (when offer-device?
     [:div.offer
      [:p [i18n/k :admin/device-offer]]
      [:div.row
       [:button.small {:disabled busy? :on {:click [:add-device]}} [i18n/k :admin/save-passkey]]
       [:button.small {:on {:click [:dismiss :offer-device?]}} [i18n/k :admin/dismiss]]]])
   (when home-tip?
     [:div.offer
      [:p [i18n/k (if (passkey/ios?) :admin/home-tip-ios :admin/home-tip)]]
      [:div.row
       (when install [:button.small {:on {:click [:install]}} [i18n/k :admin/add-home]])
       [:button.small {:on {:click [:dismiss :home-tip?]}} [i18n/k :admin/dismiss]]]])))

(defn- passkey-list
  [passkeys remove-action]
  [:ul.keys
   (for [{:keys [id label at used]} passkeys]
     [:li {:replicant/key id}
      [:span [:strong label] " " [:span.muted [i18n/k :admin/passkey-row {:date (date at)}]
                                  (when used (list ", " [i18n/k :admin/passkey-used {:date (date used)}]))]]
      [:button.small.danger {:on {:click (conj remove-action id)}} [i18n/k :admin/remove]]])])

(defn- yours
  [{:keys [me busy? device?]}]
  [:section.box
   [:h3 [i18n/k :admin/your-passkeys]]
   (passkey-list (:passkeys me) [:remove-own-passkey])
   [:div.row
    (when device? [:button.small {:disabled busy? :on {:click [:add-device]}} [i18n/k :admin/add-device]])
    [:button.small {:on {:click [:log-out]}} [i18n/k :admin/log-out]]]])

(defn- invite-form
  [{:keys [new-invite created-invite]}]
  [:section.box
   [:h3 [i18n/k :admin/invite-someone]]
   [:form.settings {:on {:submit [:create-invite]}}
    [:label.field [:span [i18n/k :admin/invite-name]]
     [:input {:value (or (:name new-invite) "") :maxlength 40 :required true
              :on {:input [:invite-form :name :event/value]}}]]
    [:label.field [:span [i18n/k :admin/role]]
     [:select {:on {:change [:invite-form :role :event/value]}}
      (for [role ["publisher" "owner"]]
        [:option {:value role :selected (= role (:role new-invite "publisher"))} (role-word role)])]]
    [:p.muted [i18n/k :admin/role-help]]
    [:button.primary {:type "submit"} [i18n/k :admin/create-invite]]]
   (when-let [{:keys [link name copied?]} created-invite]
     [:div.created
      [:p [i18n/k :admin/invite-link {:name name}]]
      [:input {:readonly true :value link}]
      [:div.row
       [:button.small {:on {:click [:copy link]}} [i18n/k (if copied? :admin/copied :admin/copy)]]
       (when (.-share js/navigator) [:button.small {:on {:click [:share link name]}} [i18n/k :admin/share]])]
      (qr link)])])

(defn- members
  [{:keys [team me]}]
  (let [own-id (get-in me [:member :id])]
    [:section.box
     [:h3 [i18n/k :admin/members]]
     [:ul.keys
      (for [{:keys [id name role passkeys]} (:members team)]
        [:li {:replicant/key id}
         [:span [:strong name] (when (= id own-id) (list " (" [i18n/k :admin/you] ")")) [:br]
          [:span.muted (if (seq passkeys)
                         (apply str (interpose " · " (map :label passkeys)))
                         [i18n/k :admin/no-passkey-yet])]]
         [:span.row
          [:select.small {:on {:change [:set-role id :event/value]}}
           (for [r ["owner" "publisher"]]
             [:option {:value r :selected (= r role)} (role-word r)])]
          (when (not= id own-id)
            [:button.small.danger {:on {:click [:remove-member id name]}} [i18n/k :admin/remove]])]])]
     (when (seq (:invites team))
       (list
        [:h3 [i18n/k :admin/invites]]
        [:ul.keys
         (for [{:keys [id name role expires]} (:invites team)]
           [:li {:replicant/key id}
            [:span [:strong name] " " [:span.muted (role-word role) ", " [i18n/k :admin/until {:time (time-of expires)}]]]
            [:button.small {:on {:click [:cancel-invite id]}} [i18n/k :admin/cancel]]])]))]))

(defn team-tab
  "Owners see the whole team and invite; everyone sees their passkeys."
  [{:keys [me] :as state}]
  [:div
   (when (= "owner" (get-in me [:member :role]))
     (list (members state) (invite-form state)))
   (yours state)])
