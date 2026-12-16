(ns creajump.worker.team
  "The admin API about people, after the caller is known
   (`creajump.worker.auth/who`):

     GET    me                         the caller and their passkeys
     POST   me/passkey-options         the request for a passkey on another device
     POST   me/logout                  this device logs out
     POST   me/passkeys/<id>/remove    one of the caller's passkeys goes
     GET    team                       members with their passkeys, open invites   (owners)
     POST   team/invites               {name, role} or {member}, [minutes]: a link  (owners)
                                       valid `minutes` (default a day, at most a day)
     POST   team/invites/<id>/cancel                                               (owners)
     POST   team/members/<id>/remove   out on every device                         (owners)
     POST   team/members/<id>/role     {role}: owner or publisher                  (owners)
     POST   team/passkeys/<id>/remove                                              (owners)"
  (:require [creajump.worker.auth :as auth]
            [creajump.worker.http :as http]
            [creajump.worker.passkey :as passkey]
            [creajump.worker.stub :as stub]))

(def default-invite-minutes (* 24 60))

(defn- answered
  "The Response to a method's answer: `{:error sentence}` is refused."
  [answer]
  (if-some [error (:error answer)]
    (http/fail 422 (if (string? error) error "That did not work."))
    (http/json 200 answer)))

(defn- me
  [env {:keys [agent member]}]
  (if agent
    (js/Promise.resolve (http/json 200 {:member member :agent true :passkeys []}))
    (.then (stub/ask env "me" {:member-id (:id member)}) answered)))

(defn- invite-minutes
  [minutes]
  (if (and (number? minutes) (<= 1 minutes default-invite-minutes))
    (js/Math.round minutes)
    default-invite-minutes))

(defn- add-invite
  [request env ^js url]
  (http/with-json request 2048
    (fn [{:keys [name role member minutes]}]
      (let [code (passkey/random-text 24)
            now (js/Date.now)
            expires (+ now (* 60 1000 (invite-minutes minutes)))]
        (.then (passkey/hash-text code)
               (fn [hash]
                 (.then (stub/ask env "addInvite" {:id (passkey/random-text 12) :hash hash :name name :role role
                                                   :member-id (when (string? member) member)
                                                   :expires expires :now now})
                        (fn [{:keys [invite error] :as answer}]
                          (if error
                            (answered answer)
                            (http/json 201 (assoc invite :link (str (.-origin url) "/admin#invite=" code))))))))))))

(defn- owner? [caller] (= "owner" (get-in caller [:member :role])))

(defn- not-allowed []
  (js/Promise.resolve (http/fail 403 "Only an owner of the site can do that.")))

(defn route
  "`segments` after me/ or team/, for `caller`."
  [^js request env ^js url segments caller]
  (let [method (.-method request)
        [area a b c] segments
        own-id (get-in caller [:member :id])]
    (case [method area]
      ["GET" "me"] (if (nil? a) (me env caller) (js/Promise.resolve (http/fail 404 "There is no such address.")))
      ["POST" "me"] (cond
                      (:agent caller) (js/Promise.resolve (http/fail 403 "The agent has no passkeys: it makes invites."))
                      (= "passkey-options" a) (auth/ask-for-passkey env url {:kind "device" :member-id own-id})
                      (= "logout" a) (.then (stub/ask env "logout" {:hash (:hash caller)}) answered)
                      (and (= "passkeys" a) (= "remove" c))
                      (.then (stub/ask env "removePasskey" {:id b :member-id own-id}) answered)
                      :else (js/Promise.resolve (http/fail 404 "There is no such address.")))
      ["GET" "team"] (if (owner? caller)
                       (.then (stub/ask env "team" {:now (js/Date.now)}) answered)
                       (not-allowed))
      ["POST" "team"] (cond
                        (not (owner? caller)) (not-allowed)
                        (and (= "invites" a) (nil? b)) (add-invite request env url)
                        (and (= "invites" a) (= "cancel" c)) (.then (stub/ask env "cancelInvite" {:id b}) answered)
                        (and (= "members" a) (= "remove" c)) (.then (stub/ask env "removeMember" {:id b}) answered)
                        (and (= "members" a) (= "role" c))
                        (http/with-json request 256
                          (fn [{:keys [role]}] (.then (stub/ask env "setRole" {:id b :role role}) answered)))
                        (and (= "passkeys" a) (= "remove" c)) (.then (stub/ask env "removePasskey" {:id b}) answered)
                        :else (js/Promise.resolve (http/fail 404 "There is no such address.")))
      (js/Promise.resolve (http/fail 404 "There is no such address.")))))
