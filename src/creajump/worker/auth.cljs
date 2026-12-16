(ns creajump.worker.auth
  "Who calls the admin API, and the passkey steps that need no login yet.

   Two kinds of caller:
     a member   a device logged in with a passkey: `Authorization: Bearer
                <session token>`. The token is random; the site keeps
                its SHA-256 (`creajump.worker.logins`).
     the agent  the creator's coding agent, with the Worker secret
                AGENT_KEY, `<expiry in ms since 1970>.<random>`, set
                through the creator's Cloudflare login just before a job
                (bin/agent-key.mjs) and valid until its expiry, at most a
                day. No key lives on the creator's computer.

   Without login, under /admin/api/auth/:
     POST invite            {code}  whose invite it is: {name, role, site}
     POST register-options  {code}  the request to make a passkey with an invite
     POST login-options     {}      the request to log in with a passkey
     POST finish            {credential, label}  the passkey's answer to either,
                            or to a logged-in member's request for a passkey
                            on another device (`POST me/passkey-options`):
                            a login answers {token, member}"
  (:require [clojure.string :as str]
            [creajump.worker.http :as http]
            [creajump.worker.passkey :as passkey]
            [creajump.worker.stub :as stub]))

(def max-agent-ms
  "An agent key may last at most this long."
  (* 24 60 60 1000))

(defn agent-key
  "AGENT_KEY when it is set and not expired, else nil."
  [env now]
  (when-some [key (http/secret env "AGENT_KEY")]
    (when-some [[_ expiry] (re-matches #"(\d{13})\.[A-Za-z0-9_-]{20,}" key)]
      (let [expiry (js/parseInt expiry 10)]
        (when (< now expiry (+ now max-agent-ms)) key)))))

(def agent-caller
  {:agent true :member {:id nil :name "Agent" :role "owner"}})

(defn who
  "A promise of the caller: `{:member {:id :name :role} :hash h}` for a
   logged-in device, `agent-caller` for the agent, nil for nobody."
  [^js request env]
  (let [token (http/bearer request)
        now (js/Date.now)]
    (if (nil? token)
      (js/Promise.resolve nil)
      (.then (http/same? (agent-key env now) token)
             (fn [agent?]
               (if agent?
                 agent-caller
                 (.then (passkey/hash-text token)
                        (fn [hash]
                          (.then (stub/ask env "session" {:hash hash :now now})
                                 (fn [{:keys [member]}] (when member {:member member :hash hash})))))))))))

(defn- relying-party
  "The site as WebAuthn knows it: its host name (the id passkeys are
   bound to) and its origin."
  [^js url]
  {:rp-id (.-hostname url) :origin (.-origin url)})

(defn- site-name
  [env ^js url]
  (.then (stub/ask env "settings" {})
         (fn [{:keys [settings]}]
           (if (str/blank? (:name settings)) (.-hostname url) (:name settings)))))

(defn- gone
  [error]
  (case error
    :known (http/fail 409 "This passkey is already saved for this site.")
    (http/fail 410 "This link has expired or was used already. Ask for a new one.")))

(defn- code-hash
  "A promise of the hash of an invite code, nil when it is no code."
  [code]
  (if (and (string? code) (re-matches #"[A-Za-z0-9_-]{20,100}" code))
    (passkey/hash-text code)
    (js/Promise.resolve nil)))

(defn- invite-info
  [request env url]
  (http/with-json request 1024
    (fn [{:keys [code]}]
      (.then (code-hash code)
             (fn [hash]
               (if (nil? hash)
                 (gone :gone)
                 (.then (js/Promise.all #js [(stub/ask env "invite" {:hash hash :now (js/Date.now)}) (site-name env url)])
                        (fn [[{:keys [invite error]} site]]
                          (if error
                            (gone error)
                            (http/json 200 (assoc invite :site site)))))))))))

(defn creation-options
  "What the browser needs to make a passkey for `member` on this site."
  [{:keys [rp-id]} site challenge {:keys [id name]} exclude]
  {:challenge challenge
   :rp {:id rp-id :name site}
   :user {:id id :name name :displayName name}
   :pubKeyCredParams (mapv (fn [alg] {:type "public-key" :alg alg}) passkey/algorithms)
   :timeout 300000
   :attestation "none"
   :authenticatorSelection {:residentKey "required" :requireResidentKey true :userVerification "required"}
   :excludeCredentials (mapv (fn [id] {:type "public-key" :id id}) exclude)})

(defn ask-for-passkey
  "A promise of the Response with the request to make a passkey:
   `kind` \"invite\" (with `invite-hash`) or \"device\" (`member-id`)."
  [env url {:keys [kind invite-hash member-id]}]
  (let [challenge (passkey/random-text 32)
        rp (relying-party url)]
    (.then (js/Promise.all #js [(stub/ask env "addChallenge"
                                          (merge rp {:challenge challenge :kind kind :invite-hash invite-hash
                                                     :member-id member-id :new-member-id (passkey/random-text 16)
                                                     :now (js/Date.now)}))
                                (site-name env url)])
           (fn [[{:keys [member exclude error]} site]]
             (if error
               (gone error)
               (http/json 200 {:options (creation-options rp site challenge member exclude)}))))))

(defn- register-options
  [request env url]
  (http/with-json request 1024
    (fn [{:keys [code]}]
      (.then (code-hash code)
             (fn [hash]
               (if (nil? hash)
                 (gone :gone)
                 (ask-for-passkey env url {:kind "invite" :invite-hash hash})))))))

(defn- login-options
  [env url]
  (let [challenge (passkey/random-text 32)
        rp (relying-party url)]
    (.then (stub/ask env "addChallenge" (merge rp {:challenge challenge :kind "login" :now (js/Date.now)}))
           (fn [{:keys [error]}]
             (if error
               (gone error)
               (http/json 200 {:options {:challenge challenge :rpId (:rp-id rp) :timeout 300000
                                         :userVerification "required" :allowCredentials []}}))))))

(defn- new-session
  "A promise of a fresh session token and its hash."
  []
  (let [token (passkey/random-text 32)]
    (.then (passkey/hash-text token) (fn [hash] {:token token :hash hash}))))

(defn- refused [sentence] (http/fail 400 sentence))

(defn- finish-registration
  "A new passkey: its answer checked against the request, its key read."
  [request env {:keys [kind member-id rp-id origin] :as challenge} credential client label]
  (let [auth-bytes (passkey/attestation->auth-data (get-in credential [:response :attestationObject]))
        data (passkey/auth-data auth-bytes)
        key (passkey/cose->jwk (:cose-key data))]
    (if-some [problem (passkey/client-data-problem client {:type "webauthn.create" :origin origin})]
      (js/Promise.resolve (refused problem))
      (.then (passkey/auth-data-problem data rp-id)
             (fn [problem]
               (cond
                 problem (refused problem)
                 (or (nil? (:credential-id data)) (not= (:credential-id data) (:id credential)))
                 (refused "The passkey answer is incomplete.")
                 (nil? key) (refused "This kind of passkey does not work here. Try another device or password manager.")
                 :else
                 (-> (passkey/import-key (:jwk key) (:alg key))
                     (.then (fn [_] (if (= "device" kind) (who request env) nil)))
                     (.then (fn [caller]
                              (if (and (= "device" kind) (not= member-id (get-in caller [:member :id])))
                                (http/fail 401 "Log in on this device first.")
                                (.then (new-session)
                                       (fn [{:keys [token hash]}]
                                         (.then (stub/ask env "register"
                                                          {:challenge challenge
                                                           :passkey {:id (:credential-id data)
                                                                     :jwk (js/JSON.stringify (clj->js (:jwk key)))
                                                                     :alg (:alg key) :label label
                                                                     :sign-count (:sign-count data)}
                                                           :session-hash hash
                                                           :now (js/Date.now)})
                                                (fn [{:keys [member error]}]
                                                  (cond
                                                    error (gone error)
                                                    (= "device" kind) (http/json 201 {:member member})
                                                    :else (http/json 201 {:token token :member member})))))))))
                     (.catch (fn [_] (refused "This kind of passkey does not work here. Try another device or password manager."))))))))))

(defn- finish-login
  [env {:keys [rp-id origin]} credential client]
  (let [response (:response credential)
        auth-bytes (passkey/b64url->bytes (:authenticatorData response))
        signature (passkey/b64url->bytes (:signature response))
        data (passkey/auth-data auth-bytes)]
    (if-some [problem (or (passkey/client-data-problem client {:type "webauthn.get" :origin origin})
                          (when (nil? signature) "The passkey answer is incomplete."))]
      (js/Promise.resolve (refused problem))
      (.then (js/Promise.all #js [(passkey/auth-data-problem data rp-id)
                                  (stub/ask env "passkey" {:id (:id credential)})])
             (fn [[problem {stored :passkey}]]
               (cond
                 problem (refused problem)
                 (nil? stored) (http/fail 401 "This passkey is not known on this site, or was removed. Ask an owner for a new invite.")
                 :else
                 (.then (passkey/verify (:jwk stored) (:alg stored) auth-bytes (:bytes client) signature)
                        (fn [ok?]
                          (let [before (:sign_count stored)
                                now-count (:sign-count data)]
                            (cond
                              (not ok?) (http/fail 401 "The passkey's signature does not match.")
                              (and (pos? before) (pos? now-count) (<= now-count before))
                              (http/fail 401 "This passkey looks copied. Remove it and make a new one.")
                              :else
                              (.then (new-session)
                                     (fn [{:keys [token hash]}]
                                       (.then (stub/ask env "login" {:passkey-id (:id stored) :sign-count now-count
                                                                     :session-hash hash :now (js/Date.now)})
                                              (fn [{:keys [member error]}]
                                                (if error
                                                  (gone error)
                                                  (http/json 200 {:token token :member member}))))))))))))))))

(defn- finish
  [request env]
  (http/with-json request 65536
    (fn [{:keys [credential label]}]
      (let [client (passkey/client-data (get-in credential [:response :clientDataJSON]))]
        (if (or (not (map? credential)) (not (string? (:id credential))) (nil? client) (not (string? (:challenge client))))
          (refused "The passkey answer is incomplete.")
          (.then (stub/ask env "takeChallenge" {:challenge (:challenge client) :now (js/Date.now)})
                 (fn [{:keys [challenge error]}]
                   (cond
                     error (gone error)
                     (= "login" (:kind challenge)) (finish-login env challenge credential client)
                     :else (finish-registration request env challenge credential client label)))))))))

(defn route
  "The passkey steps without login: `segments` after auth/."
  [^js request env ^js url segments]
  (if (not= "POST" (.-method request))
    (js/Promise.resolve (http/fail 405 "POST."))
    (case (first segments)
      "invite" (invite-info request env url)
      "register-options" (register-options request env url)
      "login-options" (login-options env url)
      "finish" (finish request env)
      (js/Promise.resolve (http/fail 404 "There is no such address.")))))
