(ns creajump.worker.logins
  "Who may use the admin, kept by the site's Durable Object in tables
   beside its events: they come and go with people and devices and
   decide nothing about the site, so they are no events.

     members     the creator's team: a name and a role, owner or
                 publisher. The id is the passkeys' user id.
     passkeys    each member's passkeys: the public key (JWK), its
                 algorithm, a label like \"iPhone\", when made and used.
                 The private key never leaves the device.
     sessions    a logged-in device: the SHA-256 of its token, not the
                 token, and when it ends (30 days after its last use).
     invites     a link to become a member, or to add a passkey to one:
                 the SHA-256 of its code, valid once, until it ends.
     challenges  a passkey request under way, for 5 minutes.

   Every function takes the Object's ctx and one map and answers a map,
   like the other methods of `creajump.worker.site`. None awaits: the
   Worker does the crypto before and after."
  (:require [creajump.text :as text]
            [worker-event-sourcing.store :as store]))

(def tables
  ["create table if not exists members (id text primary key, name text not null, role text not null, at integer not null)"
   "create table if not exists passkeys (id text primary key, member_id text not null, jwk text not null, alg integer not null, label text not null, sign_count integer not null default 0, at integer not null, used integer)"
   "create table if not exists sessions (hash text primary key, member_id text not null, passkey_id text, expires integer not null, at integer not null)"
   "create table if not exists invites (id text primary key, hash text not null unique, member_id text, name text, role text not null, expires integer not null, at integer not null)"
   "create table if not exists challenges (challenge text primary key, kind text not null, invite_hash text, member_id text, rp_id text not null, origin text not null, expires integer not null)"])

(def roles #{"owner" "publisher"})

(def session-ms
  "A device stays logged in this long after it was last used."
  (* 30 24 60 60 1000))

(def touch-ms
  "A session's end moves on at most this often: not a write per request."
  (* 60 60 1000))

(def challenge-ms (* 5 60 1000))

(def max-challenges
  "Passkey requests under way at once. A new one beyond this pushes out
   the oldest: nobody fills the table by asking without end, and nobody
   locks the team out by trying."
  500)

(def max-invites 50)

(defn- sql [^js ctx] (.-sql (.-storage ctx)))

(defn- one [db statement & params] (first (apply store/select db statement params)))

(defn- member-by-id [db id] (one db "select id, name, role, at from members where id = ?" id))

(defn- owners [db] (:n (one db "select count(*) as n from members where role = 'owner'")))

(defn- live-invite
  [db hash now]
  (one db "select id, hash, member_id, name, role, expires from invites where hash = ? and expires > ?" hash now))

(defn invite
  "What an invite's page shows before anything is made: whose it is.
   `{:invite {:name :role :member?}}` or `{:error :gone}`."
  [^js ctx {:keys [hash now]}]
  (let [db (sql ctx)]
    (if-some [{:keys [member_id name role]} (live-invite db hash now)]
      (let [member (some->> member_id (member-by-id db))]
        (if (and member_id (nil? member))
          {:error :gone}
          {:invite {:name (or (:name member) name) :role (or (:role member) role) :member? (some? member)}}))
      {:error :gone})))

(defn add-challenge!
  "A passkey request: `kind` \"invite\" (make a passkey with an invite),
   \"device\" (a logged-in member adds one) or \"login\". For an invite
   to someone new, the member id is chosen here: the passkey keeps it.
   `{:member {:id :name} :exclude [passkey ids]}`, or `{:error ...}`."
  [^js ctx {:keys [challenge kind invite-hash member-id new-member-id rp-id origin now]}]
  (let [db (sql ctx)]
    (store/exec! db "delete from challenges where expires <= ?" now)
    (when (<= max-challenges (:n (one db "select count(*) as n from challenges")))
      (store/exec! db "delete from challenges where challenge in (select challenge from challenges order by expires limit 50)"))
    (let [invited (when (= "invite" kind) (live-invite db invite-hash now))
          member-id (case kind
                      "invite" (or (:member_id invited) new-member-id)
                      "device" member-id
                      nil)
          member (some->> member-id (member-by-id db))]
      (cond
        (and (= "invite" kind) (nil? invited)) {:error :gone}
        (and (= "invite" kind) (:member_id invited) (nil? member)) {:error :gone}
        (and (= "device" kind) (nil? member)) {:error :gone}
        :else
        (do (store/exec! db (str "insert into challenges (challenge, kind, invite_hash, member_id, rp_id, origin, expires) "
                                 "values (?, ?, ?, ?, ?, ?, ?)")
                         challenge kind (when (= "invite" kind) invite-hash) member-id rp-id origin (+ now challenge-ms))
            {:member (when member-id {:id member-id :name (or (:name member) (:name invited))})
             :exclude (when member-id
                        (mapv :id (store/select db "select id from passkeys where member_id = ?" member-id)))})))))

(defn take-challenge!
  "The request a passkey answers, gone from the table: each answers
   once. `{:challenge {...}}` or `{:error :gone}`."
  [^js ctx {:keys [challenge now]}]
  (let [db (sql ctx)
        row (one db "select kind, invite_hash, member_id, rp_id, origin, expires from challenges where challenge = ?" challenge)]
    (store/exec! db "delete from challenges where challenge = ? or expires <= ?" challenge now)
    (if (and row (< now (:expires row)))
      {:challenge {:kind (:kind row) :invite-hash (:invite_hash row) :member-id (:member_id row)
                   :rp-id (:rp_id row) :origin (:origin row)}}
      {:error :gone})))

(defn- add-session!
  [db hash member-id passkey-id now]
  (store/exec! db "delete from sessions where expires <= ?" now)
  (store/exec! db "insert into sessions (hash, member_id, passkey_id, expires, at) values (?, ?, ?, ?, ?)"
               hash member-id passkey-id (+ now session-ms) now))

(defn- add-passkey!
  [db member-id {:keys [id jwk alg label sign-count]} now]
  (store/exec! db (str "insert into passkeys (id, member_id, jwk, alg, label, sign_count, at) "
                       "values (?, ?, ?, ?, ?, ?, ?)")
               id member-id jwk alg (or (text/clean-name label) "Passkey") (or sign-count 0) now))

(defn register!
  "A new passkey, checked by the Worker. With an invite (`challenge`'s
   kind \"invite\"): the invite is used up, the member made if new, and
   the device logged in with `session-hash`. A logged-in member's
   (\"device\"): only the passkey. `{:member {...}}` or `{:error ...}`."
  [^js ctx {:keys [challenge passkey session-hash now]}]
  (let [db (sql ctx)
        {:keys [kind invite-hash member-id]} challenge]
    (cond
      (one db "select id from passkeys where id = ?" (:id passkey)) {:error :known}

      (= "device" kind)
      (if (member-by-id db member-id)
        (do (add-passkey! db member-id passkey now)
            {:member (member-by-id db member-id)})
        {:error :gone})

      :else
      (let [invited (live-invite db invite-hash now)]
        (if (or (nil? invited) (and (:member_id invited) (not= member-id (:member_id invited))))
          {:error :gone}
          (do (when-not (member-by-id db member-id)
                (store/exec! db "insert into members (id, name, role, at) values (?, ?, ?, ?)"
                             member-id (:name invited) (:role invited) now))
              (store/exec! db "delete from invites where id = ?" (:id invited))
              (add-passkey! db member-id passkey now)
              (add-session! db session-hash member-id (:id passkey) now)
              {:member (member-by-id db member-id)}))))))

(defn passkey
  "A passkey by its id, with what the login checks."
  [^js ctx {:keys [id]}]
  {:passkey (one (sql ctx) "select id, member_id, jwk, alg, sign_count from passkeys where id = ?" id)})

(defn login!
  "A passkey whose signature the Worker checked logs a device in."
  [^js ctx {:keys [passkey-id sign-count session-hash now]}]
  (let [db (sql ctx)]
    (if-some [{:keys [member_id]} (one db "select member_id from passkeys where id = ?" passkey-id)]
      (do (store/exec! db "update passkeys set sign_count = ?, used = ? where id = ?" sign-count now passkey-id)
          (add-session! db session-hash member_id passkey-id now)
          {:member (member-by-id db member_id)})
      {:error :gone})))

(defn session
  "The member a session token's hash belongs to, its end moved on.
   `{:member {...}}` or `{}` when there is no such session (any more)."
  [^js ctx {:keys [hash now]}]
  (let [db (sql ctx)
        row (one db "select member_id, expires from sessions where hash = ?" hash)
        member (when (and row (< now (:expires row))) (member-by-id db (:member_id row)))]
    (cond
      (nil? row) {}
      (nil? member) (do (store/exec! db "delete from sessions where hash = ?" hash) {})
      :else (do (when (< (:expires row) (- (+ now session-ms) touch-ms))
                  (store/exec! db "update sessions set expires = ? where hash = ?" (+ now session-ms) hash))
                {:member member}))))

(defn logout!
  [^js ctx {:keys [hash]}]
  (store/exec! (sql ctx) "delete from sessions where hash = ?" hash)
  {:ok true})

(defn- passkeys-of
  [db member-id]
  (store/select db "select id, label, at, used from passkeys where member_id = ? order by at" member-id))

(defn me
  [^js ctx {:keys [member-id]}]
  (let [db (sql ctx)]
    {:member (member-by-id db member-id)
     :passkeys (passkeys-of db member-id)}))

(defn team
  "Every member with their passkeys, and the invites not yet used."
  [^js ctx {:keys [now]}]
  (let [db (sql ctx)]
    (store/exec! db "delete from invites where expires <= ?" now)
    {:members (mapv (fn [m] (assoc m :passkeys (passkeys-of db (:id m))))
                    (store/select db "select id, name, role, at from members order by at"))
     :invites (store/select db (str "select i.id, coalesce(m.name, i.name) as name, coalesce(m.role, i.role) as role, "
                                    "i.member_id, i.expires, i.at from invites i left join members m on m.id = i.member_id "
                                    "order by i.at"))}))

(defn add-invite!
  "An invite for someone new (`name`, `role`) or for a member who needs
   a passkey again (`member-id`)."
  [^js ctx {:keys [id hash name role member-id expires now]}]
  (let [db (sql ctx)
        name (text/clean-name name)]
    (store/exec! db "delete from invites where expires <= ?" now)
    (cond
      (<= max-invites (:n (one db "select count(*) as n from invites"))) {:error "There are too many open invites. Cancel some first."}
      (and member-id (nil? (member-by-id db member-id))) {:error "There is no such member."}
      (and (nil? member-id) (nil? name)) {:error "An invite needs the person's name."}
      (and (nil? member-id) (not (contains? roles role))) {:error "The role is owner or publisher."}
      :else (do (store/exec! db (str "insert into invites (id, hash, member_id, name, role, expires, at) "
                                     "values (?, ?, ?, ?, ?, ?, ?)")
                             id hash member-id (when-not member-id name) (if member-id "owner" role) expires now)
                {:invite {:id id :expires expires}}))))

(defn cancel-invite!
  [^js ctx {:keys [id]}]
  (store/exec! (sql ctx) "delete from invites where id = ?" id)
  {:ok true})

(defn- last-owner?
  [db member-id]
  (and (= "owner" (:role (member-by-id db member-id))) (<= (owners db) 1)))

(defn remove-member!
  "A member goes, with their passkeys, logins and invites: out on
   every device at once. The last owner stays."
  [^js ctx {:keys [id]}]
  (let [db (sql ctx)]
    (cond
      (nil? (member-by-id db id)) {:error "There is no such member."}
      (last-owner? db id) {:error "The last owner cannot be removed."}
      :else (do (doseq [table ["passkeys" "sessions" "invites"]]
                  (store/exec! db (str "delete from " table " where member_id = ?") id))
                (store/exec! db "delete from members where id = ?" id)
                {:ok true}))))

(defn set-role!
  [^js ctx {:keys [id role]}]
  (let [db (sql ctx)]
    (cond
      (not (contains? roles role)) {:error "The role is owner or publisher."}
      (nil? (member-by-id db id)) {:error "There is no such member."}
      (and (not= "owner" role) (last-owner? db id)) {:error "The last owner stays an owner."}
      :else (do (store/exec! db "update members set role = ? where id = ?" role id)
                {:ok true}))))

(defn remove-passkey!
  "A passkey goes, and every device logged in with it. `member-id`,
   when given, is whose it must be: a publisher removes only their own."
  [^js ctx {:keys [id member-id]}]
  (let [db (sql ctx)
        row (one db "select member_id from passkeys where id = ?" id)]
    (if (or (nil? row) (and member-id (not= member-id (:member_id row))))
      {:error "There is no such passkey."}
      (do (store/exec! db "delete from passkeys where id = ?" id)
          (store/exec! db "delete from sessions where passkey_id = ?" id)
          {:ok true}))))

(def calls
  "The Object's methods for logins, by name."
  {"invite" invite
   "addChallenge" add-challenge!
   "takeChallenge" take-challenge!
   "register" register!
   "passkey" passkey
   "login" login!
   "session" session
   "logout" logout!
   "me" me
   "team" team
   "addInvite" add-invite!
   "cancelInvite" cancel-invite!
   "removeMember" remove-member!
   "setRole" set-role!
   "removePasskey" remove-passkey!})
