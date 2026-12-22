(ns manager-svc.runs.automation
  "The API other systems start work through: a scheduler that polls
   repositories, a CI step, a script. Public listener, no cookies or login:

     POST /api/v1/<tenant>/teams/<team>/workflows/<workflow>/runs
          {\"inputs\": {...}}  → 202 {:run-id}, or 200 {:run-id :status
          :existing true ...} when the Idempotency-Key already started it.
          {\"continues\": \"<run-id>\"} makes the run continue the session
          of a finished run of the caller's: same workflow, same
          conversation and folder (a pull request with new commits). Only
          workflows in a space continue, and one run at a time: 409 while
          the earlier one works.
     GET  /api/v1/<tenant>/runs/<run-id>
          → {:run-id :status :session-id :session-url :error :result}

   The caller is an API client of the tenant (tenant.json api_clients:
   {id secret teams}) and sends its secret as a bearer token; the secret is
   a tenant secret like an LLM connection's. A run starts as the platform in
   the team's scope and remembers its client; a client reads only runs it
   started. Whoever the token doesn't belong to learns nothing: 401, also
   for a tenant that doesn't exist."
  (:require [clojure.string :as string]
            [lambda.uuid :as uuid]
            [manager-svc.auth :as auth]
            [manager-svc.client :as client]
            [manager-svc.credentials.api :as credentials]
            [manager-svc.edge.api :as edge-api]
            [manager-svc.edge.http :as edge-http]
            [manager-svc.errors :as errors]
            [manager-svc.platform.api :as platform]
            [manager-svc.platform.spec :as spec]
            [manager-svc.runs.definitions :as definitions]
            [manager-svc.runs.edd :as runs-edd]
            [manager-svc.runs.model :as model]
            [manager-svc.sessions.api :as sessions]
            [manager-svc.workers :as workers])
  (:import [java.security MessageDigest]
           [java.nio.charset StandardCharsets]))

(def ^:private id-pattern
  "[a-z0-9][a-z0-9-]{0,62}")

(def ^:private uuid-pattern
  "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

(def ^:private start-pattern
  (re-pattern (str "^/api/v1/(" id-pattern ")/teams/(" id-pattern ")/workflows/([A-Za-z0-9][A-Za-z0-9_.-]{0,62})/runs/?$")))

(def ^:private run-pattern
  (re-pattern (str "^/api/v1/(" id-pattern ")/runs/(" uuid-pattern ")/?$")))

(def max-idempotency-key 200)

(defn start-path
  [path]
  (when-let [[_ tenant team-id workflow-id]
             (re-matches start-pattern (str path))]
    {:tenant tenant :team-id team-id :workflow-id workflow-id}))

(defn run-path
  [path]
  (when-let [[_ tenant run-id]
             (re-matches run-pattern (str path))]
    {:tenant tenant :run-id (parse-uuid run-id)}))

(defn- same?
  [a b]
  (MessageDigest/isEqual (.getBytes (str a) StandardCharsets/UTF_8)
                         (.getBytes (str b) StandardCharsets/UTF_8)))

(defn- bearer
  [{:keys [headers]}]
  (when-let [[_ token]
             (re-matches #"(?i)bearer\s+(\S+)" (str (get headers "authorization")))]
    token))

(defn- client-of
  "The tenant's API client whose secret the request carries. Every client
   is compared, so the answer takes as long whichever matches."
  [system tenant request]
  (when-let [token
             (bearer request)]
    (let [matching
          (vec (for [api-client (:api-clients (platform/tenant-spec system tenant))
                     :let [secret (credentials/secret system tenant (:secret api-client))]
                     :when (and (not (string/blank? secret)) (same? secret token))]
                 api-client))]
      (first matching))))

(defn- client!
  [system tenant request]
  (or (client-of system tenant request)
      (errors/fail! 401 "Unauthorized")))

(defn run-id-of
  "The run an API client starts for an idempotency key: always the same one."
  [tenant client-id idempotency-key]
  (uuid/named (str "api-run/" tenant "/" client-id "/" idempotency-key)))

(defn- idempotency-key!
  [{:keys [headers]}]
  (let [value
        (some-> (get headers "idempotency-key") str string/trim)]
    (when (> (count value) max-idempotency-key)
      (errors/invalid! (str "Idempotency-Key is longer than " max-idempotency-key " characters")))
    (when-not (string/blank? value)
      value)))

(defn- own-run
  [system tenant api-client run-id]
  (when-let [found
             (runs-edd/run-state system run-id)]
    (when (and (= tenant (:tenant found))
               (= "api" (get-in found [:trigger :type]))
               (= (:id api-client) (get-in found [:trigger :client])))
      found)))

(defn- run-view
  [system found]
  (into {:run-id (str (:id found))}
        (remove (comp nil? val))
        {:status (some-> (:status found) name)
         :team-id (:team-id found)
         :workflow-id (:workflow-id found)
         :session-id (some-> (:session-id found) str)
         :session-url (some->> (:session-id found) (sessions/get-session system) (sessions/page-url system))
         :error (:error found)
         :result (:result found)}))

(defn- existing
  [system tenant api-client run-id]
  (when-let [found
             (own-run system tenant api-client run-id)]
    (edge-http/json 200 (assoc (run-view system found) :existing true))))

(defn- continued!
  "What a run continuing run-id carries: {:continues :root} (ids as
   strings; :root is the first run of the chain, whose folder and
   conversation every later one works in). Refuses a run that isn't the
   caller's or the same workflow's, one still working, and a workflow that
   has no space to keep the session in."
  [system api-client {:keys [tenant team-id workflow-id]} run-id]
  (let [earlier
        (or (some->> (sessions/parse-id run-id) (own-run system tenant api-client))
            (errors/not-found! "The run to continue was not found"))]
    (when-not (and (= team-id (:team-id earlier)) (= workflow-id (:workflow-id earlier)))
      (errors/invalid! "A run continues a run of the same workflow"))
    (when (model/needs-work? earlier)
      (errors/fail! 409 "The run to continue is still working"))
    (when-not (:space (definitions/workflow system tenant team-id workflow-id))
      (errors/invalid! "Only a workflow in a space keeps a session to continue"))
    {:continues (str (:id earlier))
     :root (or (get-in earlier [:trigger :root]) (str (:id earlier)))}))

(defn- start!
  [system api-client {:keys [tenant team-id workflow-id]} run-id inputs idempotency-key continued]
  (client/command (:settings system)
                  {:cmd-id :start-run
                   :id run-id
                   :attrs {:tenant tenant
                           :team-id team-id
                           :workflow-id workflow-id
                           :inputs inputs
                           :trigger (cond-> (merge {:type "api" :client (:id api-client)} continued)
                                      idempotency-key (assoc :key idempotency-key))
                           :created-by (str auth/platform-user ":api")}})
  (workers/kick!)
  (edge-http/json 202 {:run-id (str run-id)}))

(defn start
  [system request]
  (let [{:keys [tenant team-id] :as target}
        (start-path (:path request))

        api-client
        (client! system tenant request)

        _
        (when-not (spec/in-scope? (:teams api-client) team-id)
          (errors/forbidden! (str "API client " (:id api-client) " may not start work in team " team-id)))

        body
        (edge-api/json-object! request "Send a JSON object: {\"inputs\": {...}}")

        inputs
        (or (:inputs body) {})

        _
        (when-not (map? inputs)
          (errors/invalid! "inputs should be an object"))

        idempotency-key
        (idempotency-key! request)

        run-id
        (if idempotency-key
          (run-id-of tenant (:id api-client) idempotency-key)
          (random-uuid))]
    (or (when idempotency-key (existing system tenant api-client run-id))
        (try
          (start! system api-client target run-id inputs idempotency-key
                  (when (:continues body) (continued! system api-client target (:continues body))))
          (catch clojure.lang.ExceptionInfo e
            (or (when idempotency-key (existing system tenant api-client run-id))
                (throw e)))))))

(defn status
  [system request]
  (let [{:keys [tenant run-id]}
        (run-path (:path request))

        api-client
        (client! system tenant request)]
    (if-let [found
             (own-run system tenant api-client run-id)]
      (edge-http/json 200 (run-view system found))
      (errors/not-found! "Run not found"))))

(defn- no-store
  [handler]
  (fn [system request]
    (assoc-in (handler system request) [:headers "Cache-Control"] "no-store")))

(def routes
  [{:method :post :prefix "/api/v1/" :match #(start-path (:path %)) :handler (no-store start)}
   {:method :get :prefix "/api/v1/" :match #(run-path (:path %)) :handler (no-store status)}])
