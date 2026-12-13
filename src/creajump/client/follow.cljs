(ns creajump.client.follow
  "Following a site from the browser: a notification for every new
   video by Web Push, and keeping the site as a bookmark or on the home
   screen. No account, no email: the browser's push subscription is all
   the site gets (`creajump.worker.push`).

   The state's :follow says what this browser can do:
     :unset        the site has no key yet: nobody can follow
     :off          it can follow and does not
     :busy         asking the browser
     :on           it follows
     :blocked      the visitor turned notifications off for the site
     :home-screen  Safari on an iPhone or iPad: only a site opened from
                   the home screen may notify
     :none         this browser cannot notify"
  (:require [creajump.client.net :as net]
            [creajump.push :as push]))

(defonce ^{:doc "The install prompt a Chromium browser offers, kept until the visitor asks for it."}
  !install (atom nil))

(defn- ios?
  []
  (let [ua (.-userAgent js/navigator)]
    (boolean (or (re-find #"iPhone|iPad|iPod" ua)
                 ;; an iPad asks for the desktop page and says Macintosh
                 (and (re-find #"Macintosh" ua) (> (.-maxTouchPoints js/navigator) 1))))))

(defn standalone?
  "Whether the site was opened from the home screen."
  []
  (or (true? (.-standalone js/navigator))
      (.-matches (js/matchMedia "(display-mode: standalone)"))))

(defn- push-ready?
  []
  (boolean (and (.-serviceWorker js/navigator) (.-PushManager js/window) (.-Notification js/window))))

(defn- subscription
  "A promise of the browser's subscription for this site, nil when
   there is none."
  []
  (.then (.getRegistration (.-serviceWorker js/navigator) "/")
         (fn [^js registration] (when registration (.getSubscription (.-pushManager registration))))))

(defn start!
  "Finds out what this browser can do for the site with `site-key`."
  [!state site-key]
  (let [can (cond
              (nil? site-key) :unset
              (push-ready?) (if (= "denied" (.-permission js/Notification)) :blocked :off)
              (ios?) :home-screen
              :else :none)]
    (swap! !state assoc :follow can)
    (when (and (= :off can) (= "granted" (.-permission js/Notification)))
      (-> (subscription)
          (.then (fn [found] (when found (swap! !state assoc :follow :on))))
          (.catch (fn [_] nil))))))

(defn- subscribe
  "A promise of a subscription: the one the browser has for this site,
   else a new one with the site's key."
  [site-key]
  (-> (.register (.-serviceWorker js/navigator) "/sw.js")
      (.then (fn [_] (.-ready (.-serviceWorker js/navigator))))
      (.then (fn [^js registration]
               (.then (.getSubscription (.-pushManager registration))
                      (fn [found]
                        (or found
                            (.subscribe (.-pushManager registration)
                                        #js {:userVisibleOnly true
                                             :applicationServerKey (push/decode64 site-key)}))))))))

(defn follow!
  "Asks the browser, then tells the site. The browser is asked first
   and right away: Safari asks only while the tap is still going on."
  [!state site-key]
  (swap! !state assoc :follow :busy :notice nil)
  (-> (.requestPermission js/Notification)
      (.then (fn [permission]
               (if (= "granted" permission)
                 (-> (subscribe site-key)
                     (.then (fn [^js found]
                              (net/post-json "/api/follow" {:subscription (js->clj (.toJSON found))})))
                     (.then (fn [{:keys [ok]}]
                              (swap! !state assoc :follow (if ok :on :off) :notice (when-not ok :failed)))))
                 (swap! !state assoc :follow (if (= "denied" permission) :blocked :off)))))
      (.catch (fn [^js e]
                (js/console.warn "following failed" (.-message e))
                (swap! !state assoc :follow :off :notice :failed)))))

(defn unfollow!
  "The browser drops its subscription and the site forgets it."
  [!state]
  (swap! !state assoc :follow :busy :notice nil)
  (-> (subscription)
      (.then (fn [^js found]
               (when found
                 (let [endpoint (.-endpoint found)]
                   (.then (.unsubscribe found)
                          (fn [_] (net/post-json "/api/unfollow" {:endpoint endpoint})))))))
      (.then (fn [_] (swap! !state assoc :follow :off)))
      (.catch (fn [_] (swap! !state assoc :follow :on :notice :failed)))))

(defn bookmark-hint
  "How to keep the site here: nil when it was opened from the home
   screen already."
  []
  (cond
    (standalone?) nil
    (.-matches (js/matchMedia "(pointer: fine)"))
    (if (re-find #"Mac" (str (.-platform js/navigator))) :bookmark-mac :bookmark-keys)
    :else :bookmark-menu))

(defn watch-install!
  "Keeps the install prompt of a Chromium browser for the visitor's
   tap, in place of the browser's own banner."
  [!state]
  (.addEventListener js/window "beforeinstallprompt"
                     (fn [^js e]
                       (.preventDefault e)
                       (reset! !install e)
                       (swap! !state assoc :installable? true)))
  (.addEventListener js/window "appinstalled"
                     (fn [] (reset! !install nil) (swap! !state assoc :installable? false))))

(defn install!
  [!state]
  (when-let [^js prompt @!install]
    (.prompt prompt)
    (.then (.-userChoice prompt)
           (fn [_] (reset! !install nil) (swap! !state assoc :installable? false)))))
