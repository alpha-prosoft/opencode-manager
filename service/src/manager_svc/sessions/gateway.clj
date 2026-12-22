(ns manager-svc.sessions.gateway
  "Edge entry points of sessions:

     GET /sessions/<sub>/<id>   the manager hands the person over to the session host
     GET /api/gateway/auth      Traefik forward-auth for every request to a session host
     session hosts              requests reaching the manager directly wake the session

   The platform token never reaches a session host. Entering a session
   carries the person over with a one-time handoff token; the session host
   then gets its own cookie, a token bound to that session that forward-auth
   accepts only for that session's host. The token is renewed while the
   person works, but never past :until, the time their login would have
   ended: then they enter through the manager again, with the roles their
   login carries by then."
  (:require [clojure.string :as string]
            [clojure.tools.logging :as log]
            [manager-svc.cookies :as cookies]
            [manager-svc.edge.http :as edge-http]
            [manager-svc.edge.listener :as listener]
            [manager-svc.opencode :as opencode]
            [manager-svc.sessions.access :as access]
            [manager-svc.sessions.backend :as backend]
            [manager-svc.sessions.links :as links]
            [manager-svc.sessions.live :as live]
            [manager-svc.sessions.records :as records]
            [manager-svc.sessions.routing :as routing]
            [manager-svc.signin :as signin]
            [manager-svc.tokens :as tokens])
  (:import [java.net URLDecoder URLEncoder]
           [java.nio.charset StandardCharsets]))

(def starting-page
  (str "<!doctype html>\n"
       "<html><head><meta charset=\"utf-8\"><meta http-equiv=\"refresh\" content=\"3\">\n"
       "<title>Starting session</title>\n"
       "<style>body{font-family:system-ui,sans-serif;display:grid;place-items:center;height:100vh;margin:0}</style>\n"
       "</head><body><p>Starting your session&hellip; this page refreshes automatically.</p></body></html>"))

(def conversation-pattern #"^ses_[A-Za-z0-9]{8,64}$")
(def entry-pattern #"^/sessions/([^/]+)/([^/]+)$")

(defn- redirect
  [status location]
  {:status status
   :headers {"Location" location}})

(defn- starting
  []
  {:status 503
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body starting-page})

(defn- status-only
  [status]
  {:status status})

(defn- cookies-of
  [{:keys [headers]}]
  (cookies/parse (get headers "cookie")))

(defn login-deadline
  "When a login made now ends, in epoch seconds."
  [settings]
  (+ (tokens/now-seconds) (signin/login-seconds settings)))

(defn- deadline
  [claims]
  (some-> (:until claims) str parse-long))

(defn- current
  "claims while the login they were handed over from still counts."
  [claims]
  (let [until
        (deadline claims)]
    (when (and until (< (tokens/now-seconds) until))
      claims)))

(defn- session-cookie
  [settings identity session-id until]
  (cookies/set-cookie settings
                      (cookies/session-cookie settings)
                      (tokens/session-token settings identity session-id until)
                      tokens/session-ttl-seconds))

(defn- decode
  "URL-decoded text, or nil when it is not valid percent-encoding."
  [text]
  (try
    (URLDecoder/decode ^String text StandardCharsets/UTF_8)
    (catch IllegalArgumentException _
      nil)))

(defn- query-pairs
  [query-string]
  (for [part (string/split (str query-string) #"&")
        :when (seq part)]
    (let [[k v] (string/split part #"=" 2)]
      [(decode k) part (some-> v decode)])))

(defn- split-uri
  [uri]
  (let [[path query]
        (string/split (str uri) #"\?" 2)]
    [(if (string/blank? path) "/" path) query]))

(defn handoff-of
  [uri]
  (let [[_ query]
        (split-uri uri)]
    (some (fn [[k _ v]] (when (= tokens/handoff-param k) v)) (query-pairs query))))

(defn without-handoff
  [uri]
  (let [[path query]
        (split-uri uri)

        kept
        (keep (fn [[k raw _]] (when (not= tokens/handoff-param k) raw)) (query-pairs query))]
    (if (seq kept)
      (str path "?" (string/join "&" kept))
      path)))

(defn- may-open?
  "can-open?, remembered for a few seconds per person (with the roles their
   token carries) and the session's sharing, so a lock or a visibility
   change counts at once."
  [system session identity]
  (live/cached! system
                [:open (select-keys identity [:sub :tenant :teams :tenant-admin])
                 (select-keys session [:id :sub :tenant :team-id :visibility :locked-at])]
                live/decision-ttl-ms
                #(access/can-open? system session identity)))

(defn- refresh-due?
  [{:keys [expires-at]}]
  (< (- (or expires-at 0) (tokens/now-seconds))
     (quot tokens/session-ttl-seconds 2)))

(defn authorize
  "The session a request to a session host may reach, as
   [:ok session claims], or [:respond response] when it must be answered
   (redirect, 401, 404)."
  [system session-id uri request]
  (let [settings
        (:settings system)

        session
        (when session-id
          (records/one system session-id))

        handoff
        (handoff-of uri)]
    (cond
      (nil? session)
      [:respond (status-only 404)]

      handoff
      (let [identity
            (tokens/read-handoff settings handoff (str (:id session)))]
        (if (and identity (access/can-open? system session identity))
          [:respond (assoc-in (redirect 302 (str (links/session-url settings session) (without-handoff uri)))
                              [:headers "Set-Cookie"]
                              (session-cookie settings identity (:id session) (login-deadline settings)))]
          [:respond (status-only 401)]))

      :else
      (let [claims
            (current (tokens/read-session-token settings
                                                (get (cookies-of request) (cookies/session-cookie settings))
                                                (str (:id session))))]
        (cond
          (nil? claims)
          [:respond (redirect 302 (links/entry-url settings session))]

          (not (may-open? system session (tokens/identity-of claims)))
          [:respond (redirect 302 (links/manager-page settings session))]

          :else
          [:ok session claims])))))

(defn ensure-ready
  "True when the session's OpenCode answers; otherwise asks for a start
   unless one is pending already or the session is being deleted."
  [system {:keys [id pending]}]
  (cond
    (live/known-ready? system id)
    true

    (backend/active? (live/backend-of system) id)
    (live/ready? system id)

    (contains? #{:start :delete} pending)
    false

    :else
    (do
      (try
        (records/command! system :start-session id)
        (records/kick-lifecycle!)
        (catch Exception e
          (log/warn "Could not request session start" id (ex-message e))))
      false)))

(defn- directory-of
  "The folder a conversation of a space lives in: the run's the link names,
   else what the server says; nil (the workspace) when it can't be asked."
  [system session conversation run-id]
  (when (get-in session [:labels :space])
    (cond
      run-id
      (links/run-directory run-id)

      conversation
      (access/guarded nil
                      (fn []
                        (some #(when (= conversation (:id %)) (:directory %))
                              (opencode/conversations (backend/service-url (live/backend-of system) (:id session))
                                                      (links/secret-key (:settings system) (:id session)))))))))

(defn enter
  [{:keys [settings] :as system} {:keys [path query headers] :as request}]
  (let [[_ sub session-id]
        (re-matches entry-pattern path)

        identity
        (:identity (listener/caller settings (cookies-of request) (get headers "authorization")))

        session
        (when identity
          (records/one system session-id))

        conversation
        (:conversation query)

        run-id
        (links/parse-id (:run query))]
    (cond
      (nil? identity)
      (redirect 303 (str "/login?next=" (URLEncoder/encode ^String path StandardCharsets/UTF_8)))

      (and conversation (not (re-matches conversation-pattern conversation)))
      (edge-http/error 422 "Invalid conversation")

      (or (nil? session)
          (not= sub (:sub session))
          (not (access/can-view? system session identity)))
      (status-only 404)

      (not (access/can-open? system session identity))
      (redirect 303 (links/page-path session))

      :else
      (redirect 303 (str (links/session-url settings session)
                         (links/open-path session conversation (directory-of system session conversation run-id))
                         "?" tokens/handoff-param "=" (tokens/handoff-token settings identity (str (:id session))))))))

(defn forward-auth
  "Traefik's question about a request to a session host. Only the forwarded
   host counts, and the session cookie must be bound to that host's session."
  [{:keys [settings] :as system} {:keys [headers] :as request}]
  (let [session-id
        (links/session-id-from-host settings (get headers "x-forwarded-host"))

        [outcome result claims]
        (if session-id
          (authorize system session-id (or (get headers "x-forwarded-uri") "/") request)
          [:respond (status-only 404)])]
    (cond
      (= :respond outcome)
      result

      (not (ensure-ready system result))
      (starting)

      :else
      (do
        (records/touch! system (:id result))
        {:status 200
         :headers (cond-> {"Authorization" (opencode/basic-auth (links/secret-key settings (:id result)))}
                    (refresh-due? claims) (assoc "Set-Cookie" (session-cookie settings
                                                                              (tokens/identity-of claims)
                                                                              (:id result)
                                                                              (deadline claims))))}))))

(defn wake
  "Host handler: a request for a session host that reached the manager."
  [{:keys [settings] :as system} {:keys [host path query-string] :as request}]
  (when-let [session-id
             (when (not= routing/forward-auth-path path)
               (links/session-id-from-host settings host))]
    (let [uri
          (str path (when (seq query-string) (str "?" query-string)))

          [outcome result]
          (authorize system session-id uri request)]
      (if (= :respond outcome)
        result
        (do
          (ensure-ready system result)
          (starting))))))

(def routes
  [{:method :get :path routing/forward-auth-path :handler forward-auth}
   {:method :get :prefix "/sessions/" :match #(some? (re-matches entry-pattern (:path %))) :handler enter}])

(def host-handlers
  [wake])
