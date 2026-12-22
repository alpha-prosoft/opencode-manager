(ns manager-svc.sessions.api
  "Facade other domains use for sessions (sandboxed OpenCode instances).
   Session maps are the aggregate: {:id (uuid) :sub :email :name
   :description :visibility :labels :env :image :tenant :team-id :project :run-id :activity
   :created-at :last-activity-at :stopped-at :locked-by :locked-at
   :forked-from}."
  (:require [lambda.uuid :as uuid]
            [manager-svc.sessions.access :as access]
            [manager-svc.sessions.aggregate :as aggregate]
            [manager-svc.sessions.backend :as backend]
            [manager-svc.sessions.links :as links]
            [manager-svc.sessions.live :as live]
            [manager-svc.sessions.records :as records]
            [manager-svc.sessions.storage :as storage]
            [manager-svc.sessions.views :as views]
            [manager-svc.signing :as signing]))

(defn get-session
  "The session aggregate with its :secret-key and :sandbox config (without
   files), or nil. Never hand this map to the UI."
  [system session-id]
  (when-let [session
             (records/one system session-id)]
    (assoc session
           :secret-key (links/secret-key (:settings system) (:id session))
           :sandbox (storage/load-sandbox (:settings system) (:id session)))))

(def config-mount
  "Where a sandbox finds its config files (read-only)."
  backend/config-mount)

(def workspace-mount
  "Where a sandbox finds its workspace."
  links/workspace-dir)

(defn platform-owned?
  "True for a session a platform run started: it works with team credentials."
  [session]
  (access/platform-owned? session))

(defn workflow-team
  "The team whose workflow the session runs: its own, unless it is a fork
   that landed in another team."
  [session]
  (aggregate/workflow-team session))

(defn can-view?
  "caller: a [:meta :user] map or an edge identity."
  [system session caller]
  (access/can-view? system session caller))

(defn visible-rows
  "Directory rows of the sessions of caller's tenant that caller may see:
   their own, those shared with them and, for admins, their teams'."
  [system caller]
  (when-let [tenant
             (:tenant caller)]
    (access/visible-to system caller (records/rows system tenant))))

(defn session-limit-error
  "Why the team may not run another session beside its running ones (a
   count), or nil: team.json's budget.max_running_sessions."
  [system tenant team-id running]
  (live/limit-error system tenant team-id running))

(defn parse-id
  "A session or run id as a UUID, from a UUID or its text; nil otherwise."
  [value]
  (links/parse-id value))

(def conversation-label
  "The session label naming the conversation a person opens first."
  (name links/conversation-label))

(defn describe-session
  "What caller sees of a session, the Session shape :get-session returns
   (without usage and audit counts)."
  [system session caller]
  (let [status
        (backend/status (live/backend-of system) (:id session))]
    (views/session-view system {(:id session) status} session caller)))

(defn session-count
  "Sessions of a tenant."
  [system tenant]
  (count (records/rows system tenant)))

(defn create-session!
  "Creates and starts a session, as SessionService.create. opts:
   {:identity {:sub :email :name} :tenant :team-id (both required) :name
    :description :visibility :labels :env :image :project :run-id :activity :sandbox
    (what storage.write_sandbox gets)
    :start? (default true)}.
   Returns the session map."
  [system {:keys [id identity sandbox start?] :or {start? true} :as opts}]
  (let [session-id
        (or id (uuid/gen))

        settings
        (:settings system)]
    (storage/prepare! settings session-id)
    (when sandbox
      (storage/write-sandbox! settings session-id sandbox))
    (records/command! system :create-session session-id
                      (merge (select-keys opts [:name :description :visibility :labels :env :image
                                                :tenant :team-id :project :run-id :activity])
                             {:sub (:sub identity)
                              :email (:email identity)
                              :start start?}))
    (records/kick-lifecycle!)
    (get-session system session-id)))

(defn- running?
  [system session-id]
  (backend/active? (live/backend-of system) session-id))

(defn space-session-id
  "The one session of a space: of a team's, or (team-id nil) of one the
   tenant opens to several teams."
  [tenant team-id space-id]
  (links/space-session-id tenant team-id space-id))

(defn replace-sandbox!
  "Gives a session that doesn't run another sandbox: its files are written
   anew and its container is made again at the next start. Answers false,
   changing nothing, while it runs or is being started or stopped."
  [system session-id sandbox]
  (let [session
        (records/one system session-id)]
    (if (and session (nil? (:pending session)) (not (running? system session-id)))
      (do
        (storage/write-sandbox! (:settings system) session-id sandbox)
        (backend/delete! (live/backend-of system) session-id)
        true)
      false)))

(defn start-session!
  [system session-id]
  (records/command! system :start-session session-id)
  (records/kick-lifecycle!))

(defn ensure-started!
  "Starts the session unless it runs or is on its way: also one whose last
   start failed or whose container died."
  [system session-id]
  (let [session
        (records/one system session-id)]
    (when (and session (nil? (:pending session)) (not (running? system session-id)))
      (start-session! system session-id))))

(defn stop-session!
  [system session-id]
  (records/command! system :stop-session session-id)
  (records/kick-lifecycle!))

(defn ready?
  "True when the session's OpenCode server answers."
  [system session-id]
  (live/ready? system session-id))

(defn running-session-ids
  "Running sessions of every tenant, or of one."
  ([system]
   (live/running-ids system (records/rows system)))
  ([system tenant]
   (live/running-ids system (records/rows system tenant))))

(defn running-count
  "Running sessions of a team: its directory rows against one backend status read."
  [system tenant team-id]
  (count (live/running-ids system (records/rows system tenant team-id))))

(defn label!
  [system session-id key value]
  (records/command! system :label-session session-id {:key (name key) :value (str value)}))

(defn touch!
  [system session-id]
  (records/touch! system session-id))

(defn secret-key
  "The session's OpenCode server password, which its sandbox also presents to
   the LLM and MCP gateways. Put it in the sandbox env as OPENCODE_SERVER_PASSWORD."
  [system session-id]
  (links/secret-key (:settings system) session-id))

(defn session-base-url
  "Internal URL of the session's OpenCode server (for the runner and collectors)."
  [system session-id]
  (backend/service-url (live/backend-of system) session-id))

(defn entry-url
  "Public URL a person opens to enter the session, at {:conversation :run}
   when given."
  ([system session]
   (entry-url system session nil))
  ([system session target]
   (links/entry-url (:settings system) session target)))

(defn entry-path
  "entry-url below the manager's own address, as the UI links it."
  [session target]
  (links/entry-path session target))

(defn page-url
  "Public URL of the session's page in the UI."
  [system session]
  (links/manager-page (:settings system) session))

(defn workspace-dir
  "Path of the session's workspace on the shared mount."
  [system session-id]
  (str (storage/workspace (:settings system) session-id)))

(defn hand-over!
  "Gives files written into the session (e.g. a cloned repository) to the sandbox user."
  [system session-id]
  (storage/hand-over! (:settings system) session-id))

(defn mcp-servers
  "MCP server ids the session's sandbox config allows."
  [system session-id]
  (storage/mcp-servers (:settings system) session-id))

(defn session-by-key
  "The session a sandbox key belongs to, for one of purposes (\"llm\",
   \"mcp\", \"tools\", \"telemetry\"), or nil. Keys of a stopped or
   locked session are refused."
  [system key purposes]
  (when-let [session-id
             (signing/derived-key-owner (:settings system) key purposes)]
    (when-let [session
               (get-session system session-id)]
      (when-not (or (:stopped-at session) (:locked-at session))
        session))))
