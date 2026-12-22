(ns manager-svc.runs.executor
  "Carries runs forward, replacing the Temporal RunWorkflow. Each pass reads a
   run, performs the side effect its status calls for and records the outcome
   with a lifecycle command:

     :queued / :preparing  prepare the workspace, create the session      -> :running
     :running              wait for the session, prompt the agent         -> :awaiting-result
                           (interactive runs complete here)
     :awaiting-result      wait for the submission; nudge the agent, fall
                           back to the next model; finalize the result    -> :finalizing
     :finalizing           stop the session, follow CI or complete        -> :following-ci | :completed
     :following-ci         poll the build, start the failure follow-up    -> :completed

   Finished runs still get their session released and the team notified.
   Everything a pass needs is on the run aggregate, so passes are idempotent
   and the executor simply picks up where it was after a restart: a
   conversation is labelled on the session before the agent is prompted, so
   a repeated pass reuses it instead of prompting a second agent. A failing
   step is retried on the next pass, up to three times in a row, unless the
   error is permanent (bad inputs, missing definitions). Runs advance on the
   bounded :runs/executor pool."
  (:require [clojure.java.io :as io]
            [clojure.string :as string]
            [clojure.tools.logging :as log]
            [lambda.uuid :as uuid]
            [manager-svc.auth :as auth]
            [manager-svc.client :as client]
            [manager-svc.config :as config]
            [manager-svc.credentials.api :as credentials]
            [manager-svc.http :as http]
            [manager-svc.opencode :as opencode]
            [manager-svc.platform.api :as platform]
            [manager-svc.runs.ci :as ci]
            [manager-svc.runs.definitions :as definitions]
            [manager-svc.runs.edd :as edd]
            [manager-svc.runs.handlers :as handlers]
            [manager-svc.runs.model :as model]
            [manager-svc.runs.sandbox :as sandbox]
            [manager-svc.runs.submissions :as submissions]
            [manager-svc.sessions.api :as sessions]
            [manager-svc.time :as time])
  (:import [java.util.concurrent ConcurrentHashMap ExecutorService RejectedExecutionException]
           [java.util.function Function]))

(def ready-timeout-seconds (* 30 60))

(def result-timeout-seconds (* 3 60 60))

(def max-nudges 2)

(def idle-grace-seconds 20)

(def submission-grace-seconds 120)

(def opencode-retry-limit 3)

(def step-attempts 3)

(def max-passes 25)

(def attempt-label
  "Session label <model-index>:<conversation> of the conversation the run
   prompts with its current model."
  "run-conversation")

(def nudge-text
  "You have not submitted your result yet. Call the `%s` tool now with your complete result.")

(defn session-id-for
  "The session of a run; derived from the run so preparing twice finds it."
  [run-id]
  (uuid/named (str "run-session:" run-id)))

(def space-label
  "Session label naming the space a shared session is."
  :space)

(def space-note
  "Told to an agent that works on a shared server, where the platform can't
   tell from the call which run a result is for."
  "This is run %s. When you call `%s`, pass \"run\": \"%s\" with your result.")

(def space-teams-label
  "Session label of a space the tenant opens to several teams: their ids,
   comma separated, or * for every team. Their members may work in it."
  :space-teams)

(def space-session-id
  model/space-session-id)

(defn run-session-id
  "The session a run works in: its space's shared one, else its own."
  [system run workflow]
  (if-let [space
           (definitions/space system (:tenant run) (:team-id run) (:space workflow))]
    (space-session-id (:tenant run) space)
    (session-id-for (:id run))))

(defn space-agent-id
  "What a workflow's agent is called on a shared server: the agent's id,
   with its team in front where several teams' agents meet, and with the
   workflow behind when the workflow adds instructions of its own."
  [space team-id workflow]
  (cond->> (:agent workflow)
    (get-in workflow [:options :instructions-file]) (#(str % "-" (:id workflow)))
    (= :tenant (:level space)) (str team-id "-")))

(def root-run-id
  model/root-run-id)

(defn run-directory
  "A run's folder in a shared session's workspace, below root: its own, or
   the one of the run it continues."
  [root run]
  (str (io/file (str root) "runs" (root-run-id run))))

(defn in-space?
  [session]
  (some? (get-in session [:labels space-label])))

(defn- entry-of
  "Where a run's link enters its session: its own conversation and folder on
   a shared server."
  [run session]
  (when (in-space? session)
    {:run (root-run-id run) :conversation (:conversation run)}))

(defn permanent
  [message]
  (ex-info message {:permanent true}))

(defn- seconds-since
  [iso now]
  (if iso
    (time/seconds-between iso now)
    Long/MAX_VALUE))

(defn- record!
  [system run cmd-id attrs]
  (client/command (:settings system) (cond-> {:cmd-id cmd-id :id (:id run)}
                                       attrs (assoc :attrs attrs))))

(defn- workflow!
  [system run]
  (or (definitions/workflow system (:tenant run) (:team-id run) (:workflow-id run))
      (throw (permanent (definitions/missing-workflow (:team-id run) (:workflow-id run))))))

(defn owner
  [settings run]
  (let [sub
        (or (model/person run) auth/platform-user)]
    {:sub sub
     :email (str sub "@" (:email-domain settings))
     :name sub}))

(defn author
  [settings run]
  (if-let [person (model/person run)]
    [(str person " (via Agent Platform)") (str person "@" (:email-domain settings))]
    ["Agent Platform" (str "agent-platform@" (:email-domain settings))]))

(defn run-context
  [system run workflow]
  (let [session-id
        (or (:session-id run) (run-session-id system run workflow))

        session
        (when (:session-id run)
          (sessions/get-session system session-id))

        workspace
        (sessions/workspace-dir system session-id)]
    {:system system
     :run run
     :team (definitions/team system (:tenant run) (:team-id run))
     :workflow workflow
     :options (:options workflow)
     :inputs (:inputs run)
     :continues (get-in run [:trigger :continues])
     :workspace (if (:space workflow)
                  (run-directory workspace run)
                  (str workspace))
     :session-url (if session (str (sessions/entry-url system session (entry-of run session))) "")
     :author (author (:settings system) run)
     :record! (fn [cmd-id attrs] (record! system run cmd-id attrs))}))

(defn session-title
  [workflow run]
  (let [pull-request
        (get-in run [:inputs :pull-request])

        title
        (get-in run [:inputs :title])]
    (cond
      pull-request (str (:name workflow) (if (= :gerrit (model/scm-provider run)) " · Change " " · PR #") pull-request)
      (not (string/blank? title)) title
      :else (:name workflow))))

(defn visibility
  "A team-scoped session keeps what its team admin chose; a person's
   interactive session starts private (tenant-wide for a tenant workflow);
   other sessions are shared as the workflow says."
  [workflow activity run]
  (let [team?
        (= "team" (:visibility workflow))]
    (cond
      (:session-visibility run) (keyword (:session-visibility run))
      (and (:interactive activity) (not (model/platform-created? run))) (if team? :private :tenant)
      team? :team
      :else :tenant)))

(defn agent-prompt
  [system tenant team-id agent options]
  (let [base
        (or (:prompt agent)
            (platform/read-team-file system tenant team-id (:prompt-file agent)))]
    (if-let [instructions (:instructions-file options)]
      (str base "\n\n" (platform/read-team-file system tenant team-id instructions))
      base)))

(defn check-session-limit!
  [system tenant team-id]
  (when-let [message
             (sessions/session-limit-error system tenant team-id (sessions/running-count system tenant team-id))]
    (throw (ex-info message {:status 422 :message message}))))

(declare release-session!)

(defn- release-if-finished!
  "A run cancelled while its session was being prepared releases the
   session right away; nothing else would, as the run never recorded it."
  [system run-id session-id]
  (let [current
        (edd/run-state system run-id)]
    (when (and current (model/finished? current) (nil? (:session-id current)))
      (release-session! system current session-id))))

(defn- space-agents
  "{agent-id {:agent :prompt}} of every workflow that runs in the space."
  [system tenant space]
  (into (array-map)
        (for [{:keys [team-id workflow]} (definitions/space-workflows system tenant space)
              :let [agent (definitions/agent-spec system tenant team-id (:agent workflow))]
              :when agent]
          [(space-agent-id space team-id workflow)
           {:agent agent
            :prompt (agent-prompt system tenant team-id agent (:options workflow))}])))

(defn- space-teams
  [{:keys [level teams]}]
  (when (= :tenant level)
    (if (= "*" teams) "*" (string/join "," teams))))

(def space-version-label
  "Session label of a space: which configuration its sandbox was built from."
  :space-version)

(defn- space-sandbox
  [system tenant space harness session-id]
  (sandbox/space-sandbox system
                         {:session-id session-id
                          :tenant tenant
                          :team-id (:team space)
                          :team (definitions/team system tenant (:team space))
                          :harness harness
                          :agents (space-agents system tenant space)}))

(defn sandbox-version
  "What tells one sandbox configuration from another."
  [sandbox]
  (str (hash (dissoc sandbox :env))))

(defn- refresh-space-session!
  "A space whose harness or agents changed since its sandbox was built gets
   the new one while it is stopped, so its next start runs on it. A running
   space keeps what it started with."
  [system tenant space harness session]
  (let [built
        (space-sandbox system tenant space harness (:id session))

        version
        (sandbox-version built)]
    (when (and (not= version (get-in session [:labels space-version-label]))
               (sessions/replace-sandbox! system (:id session) built))
      (sessions/label! system (:id session) space-version-label version))))

(defn- create-space-session!
  [system {:keys [tenant]} space harness session-id]
  (let [settings
        (:settings system)

        team-id
        (:team space)

        built
        (space-sandbox system tenant space harness session-id)]
    (sessions/create-session!
     system
     {:id session-id
      :identity {:sub auth/platform-user
                 :email (str auth/platform-user "@" (:email-domain settings))
                 :name auth/platform-user}
      :name (or (not-empty (:name space)) (:id space))
      :description (:description space)
      :visibility (keyword (or (:visibility space) "team"))
      :tenant tenant
      :team-id team-id
      :labels (cond-> {space-label (:id space)
                       space-version-label (sandbox-version built)}
                (space-teams space) (assoc space-teams-label (space-teams space)))
      :sandbox built})))

(defonce ^:private space-locks
  (ConcurrentHashMap.))

(defn- space-lock
  [session-id]
  (.computeIfAbsent ^ConcurrentHashMap space-locks session-id (reify Function (apply [_ _] (Object.)))))

(defn- ensure-space-session!
  "The space's session, on its way up: created by the first run that needs
   it, given its current configuration when it doesn't run and that
   changed, and started again when it stopped, failed to start or died.
   One run at a time decides, so two runs reaching a new space together
   never both create it: creating writes the sandbox's files, and writing
   them again under a server that is starting takes them away from it."
  [system run space harness session-id]
  (locking (space-lock session-id)
    (if-let [existing
             (sessions/get-session system session-id)]
      (do
        (when-not (= (:team space) (:team-id existing))
          (throw (permanent (str "Space " (:id space) " moved from team " (:team-id existing) " to " (:team space)
                                 ": delete its session so the next run creates it there"))))
        (refresh-space-session! system (:tenant run) space harness existing)
        (sessions/ensure-started! system session-id))
      (do
        (check-session-limit! system (:tenant run) (:team space))
        (create-space-session! system run space harness session-id)))))

(defn- earlier?
  [a b]
  (neg? (compare [(str (:created-at a)) (str (:id a))]
                 [(str (:created-at b)) (str (:id b))])))

(defn- waits-for-its-chain?
  "True while an earlier run of the same chain still works: they share one
   folder and one conversation, so they take turns."
  [system run]
  (boolean
   (when (get-in run [:trigger :continues])
     (some #(and (not= (:id run) (:id %))
                 (= (root-run-id run) (root-run-id %))
                 (earlier? % run))
           (client/query (:settings system) {:query-id :list-pending-runs})))))

(defn- prepare-in-space!
  "Puts the run's files into its own folder of the space's session, which
   is created by the first run that needs it and started again when it
   stopped."
  [system run workflow space activity]
  (let [session-id
        (space-session-id (:tenant run) space)

        harness
        (or (definitions/harness-spec system (:tenant run) (:team space) (:harness space))
            (throw (permanent (str "Harness " (:harness space) " of space " (:id space) " is missing or invalid"))))]
    (if (waits-for-its-chain? system run)
      :wait
      (do
        (ensure-space-session! system run space harness session-id)
        (handlers/prepare! (run-context system run workflow))
        (sessions/hand-over! system session-id)
        (record! system run :record-run-session {:session-id session-id
                                                 :interactive (boolean (:interactive activity))
                                                 :models (vec (get-in harness [:llm :models]))})
        :progress))))

(defn- prepare-own-session!
  "Prepares and creates the run's own session; a repeated pass finds it."
  [system run workflow agent activity]
  (let [{:keys [tenant team-id]}
        run

        harness
        (definitions/harness-spec system tenant team-id (:harness workflow))

        session-id
        (session-id-for (:id run))]
    (when-not (sessions/get-session system session-id)
      (check-session-limit! system tenant team-id)
      (let [ctx
            (run-context system run workflow)

            settings
            (:settings system)]
        (handlers/prepare! ctx)
        (sessions/create-session!
         system
         {:id session-id
          :identity (owner settings run)
          :name (session-title workflow run)
          :description (:description workflow)
          :visibility (visibility workflow activity run)
          :tenant tenant
          :team-id team-id
          :project (:project run)
          :run-id (:id run)
          :activity (:activity run)
          :labels {:workflow (:workflow-id run) :activity (:activity run)}
          :sandbox (sandbox/session-sandbox system
                                            {:session-id session-id
                                             :tenant tenant
                                             :team-id team-id
                                             :workflow workflow
                                             :agent agent
                                             :harness harness
                                             :team (:team ctx)
                                             :prompt (agent-prompt system tenant team-id agent (:options ctx))
                                             :interactive (:interactive activity)
                                             :result-tool (:result-tool activity)
                                             :run-id (:id run)})})
        (sessions/hand-over! system session-id)))
    (record! system run :record-run-session {:session-id session-id
                                             :interactive (boolean (:interactive activity))
                                             :models (vec (get-in harness [:llm :models]))})
    (release-if-finished! system (:id run) session-id)
    :progress))

(defn- prepare!
  [system run]
  (when (= :queued (:status run))
    (record! system run :mark-run-preparing nil))
  (let [workflow
        (workflow! system run)

        {:keys [tenant team-id]}
        run

        agent
        (definitions/agent-spec system tenant team-id (:agent workflow))

        activity
        (platform/activity system (:activity run))

        space
        (definitions/space system tenant team-id (:space workflow))]
    (when-not (and agent (definitions/harness-spec system tenant team-id (:harness workflow)))
      (throw (permanent "The workflow's agent or harness is missing or invalid")))
    (cond
      space
      (prepare-in-space! system run workflow space activity)

      (:space workflow)
      (throw (permanent (str "Space " (:space workflow) " is neither the team's nor one the tenant opens to it")))

      :else
      (prepare-own-session! system run workflow agent activity))))

(defn- opencode-access
  "[base-url password] of the run's OpenCode server; in a space the base
   URL names the run's own folder, where its conversations live."
  [system run]
  (let [session
        (or (sessions/get-session system (:session-id run))
            (throw (permanent (str "Session " (:session-id run) " not found"))))

        server
        (sessions/session-base-url system (:session-id run))]
    [(if (in-space? session)
       {:url server :directory (run-directory sessions/workspace-mount run)}
       server)
     (sessions/secret-key system (:session-id run))]))

(defn- waiting-for-session
  "Why a run can't talk to its session yet; requests a start when the
   session stopped meanwhile. Throws when it can't start."
  [system run now]
  (let [session
        (sessions/get-session system (:session-id run))]
    (cond
      (nil? session)
      (throw (permanent (str "Session " (:session-id run) " not found")))

      (:error session)
      (throw (permanent (str "The session could not start: " (:error session))))

      (> (seconds-since (:status-at run) now) ready-timeout-seconds)
      (throw (permanent "The session did not become ready within 30 minutes"))

      (and (nil? (:pending session)) (:stopped-at session))
      (do
        (sessions/start-session! system (:session-id run))
        :wait)

      :else
      :wait)))

(defn reusable-conversation
  "The conversation a previous pass created for the run's current model, or nil."
  [session run]
  (let [[index conversation]
        (some-> (get-in session [:labels (keyword attempt-label)]) (string/split #":" 2))]
    (when (and conversation (= (str (or (:model-index run) 0)) index))
      conversation)))

(defn space-conversation-title
  "What a run's conversation on a shared server is called: its session title
   and, after a model gave up, which attempt it is. The title is how a
   later pass finds the conversation again."
  [workflow run]
  (let [attempt
        (or (:model-index run) 0)]
    (cond-> (session-title workflow run)
      (pos? attempt) (str " (attempt " (inc attempt) ")"))))

(defn- continued-conversation
  "The conversation of the run this one continues, while the same model
   still serves it."
  [system run]
  (when (zero? (or (:model-index run) 0))
    (when-let [earlier
               (some->> (get-in run [:trigger :continues]) sessions/parse-id (edd/run-state system))]
      (:conversation earlier))))

(defn- space-conversation!
  "The run's conversation in its folder: the one it continues while the
   server still has it (a space whose session was deleted starts anew), the
   one an earlier pass created, or a new one."
  [system run workflow base-url password]
  (let [title
        (space-conversation-title workflow run)

        continued
        (continued-conversation system run)

        existing
        (opencode/conversations base-url password)]
    (or (some #(when (= continued (:id %)) continued) existing)
        (some #(when (= title (:title %)) (:id %)) existing)
        (opencode/create-session! base-url password title))))

(defn prompted?
  "True when the conversation already holds this run's prompt: on a shared
   server every prompt names its run."
  [messages run]
  (boolean (some #(string/includes? (str (:text %)) (str (:id run))) (mapcat :parts messages))))

(defn- conversation!
  "The run's conversation for its current model: the one a previous pass
   labelled, else a new one, labelled before anyone prompts it. On a shared
   server it is found by its title in the run's folder instead, so the
   session's labels don't grow with every run."
  [system run workflow base-url password]
  (let [session
        (sessions/get-session system (:session-id run))]
    (if (in-space? session)
      (space-conversation! system run workflow base-url password)
      (or (reusable-conversation session run)
          (let [conversation
                (opencode/create-session! base-url password (:name workflow))]
            (sessions/label! system (:session-id run) sessions/conversation-label conversation)
            (sessions/label! system (:session-id run) attempt-label (str (or (:model-index run) 0) ":" conversation))
            conversation)))))

(defn prompt-in-space
  "The prompt of a run on a shared server: the agent is told which run it
   is, to name it when it submits its result."
  [text run result-tool]
  (if result-tool
    (str text "\n\n" (format space-note (:id run) result-tool (:id run)))
    (str text "\n\n(Run " (:id run) ")")))

(defn- prompt!
  "Sends text to the run's conversation. On a shared server it goes to the
   workflow's own agent and names the run."
  [system run workflow {:keys [base-url password conversation model text]}]
  (let [model-ref
        (str sandbox/provider-id "/" model)]
    (if (:space workflow)
      (opencode/prompt-async! base-url password conversation model-ref
                              (prompt-in-space text run (:result-tool (platform/activity system (:activity run))))
                              (space-agent-id (definitions/space system (:tenant run) (:team-id run) (:space workflow))
                                              (:team-id run)
                                              workflow))
      (opencode/prompt-async! base-url password conversation model-ref text))))

(defn- start-conversation!
  [system run now]
  (if-not (sessions/ready? system (:session-id run))
    (waiting-for-session system run now)
    (let [workflow
          (workflow! system run)

          model
          (nth (:models run) (or (:model-index run) 0))

          text
          (handlers/prompt (run-context system run workflow))]
      (if (nil? text)
        (record! system run :complete-run nil)
        (let [[base-url password]
              (opencode-access system run)

              conversation
              (conversation! system run workflow base-url password)

              messages
              (opencode/messages base-url password conversation)]
          (when-not (if (:space workflow) (prompted? messages run) (seq messages))
            (prompt! system run workflow {:base-url base-url :password password :conversation conversation
                                          :model model :text text}))
          (record! system run :record-run-conversation {:conversation conversation :model model})
          (when (:interactive run)
            (record! system run :complete-run nil))))
      :progress)))

(defn- model-unavailable
  [message]
  (ex-info message {:model-unavailable true}))

(defn conversation-state
  "Whether the agent is still working (:busy) or has stopped (:idle); throws
   {:model-unavailable true} when the model can't serve the conversation."
  [system run]
  (let [[base-url password]
        (opencode-access system run)

        status
        (get (opencode/session-statuses base-url password) (:conversation run))]
    (when (= "retry" (:type status))
      (when (or (= "free_tier_limit" (get-in status [:action :reason]))
                (>= (or (:attempt status) 0) opencode-retry-limit))
        (throw (model-unavailable (or (:message status) "The model is not available")))))
    (if (and status (not= "idle" (:type status)))
      :busy
      (do
        (try
          (opencode/last-reply base-url password (:conversation run))
          (catch clojure.lang.ExceptionInfo e
            (if (:opencode-error (ex-data e))
              (throw (model-unavailable (ex-message e)))
              (throw e))))
        :idle))))

(defn- busy?
  [system run]
  (try
    (= :busy (conversation-state system run))
    (catch Exception _
      false)))

(defn- finalize!
  [system run]
  (let [workflow
        (workflow! system run)

        {:keys [tool payload]}
        (:submission run)

        submission
        (submissions/validate-submission tool payload)

        result
        (handlers/finalize! (run-context system run workflow) submission)]
    (record! system run :finalize-run {:result result})
    :progress))

(defn- no-result
  [reasons]
  (str "No result: " (if (seq reasons)
                       (string/join "; " reasons)
                       "the agent finished without submitting a result")))

(defn- abort-quietly!
  [system run]
  (try
    (let [[base-url password] (opencode-access system run)]
      (opencode/abort! base-url password (:conversation run)))
    (catch Exception e
      (log/warn "Aborting conversation failed" (:id run) (ex-message e)))))

(defn- next-model!
  [system run message]
  (log/warn "Model" (:model run) "unavailable for run" (:id run) message)
  (abort-quietly! system run)
  (if (< (inc (or (:model-index run) 0)) (count (:models run)))
    (record! system run :record-model-unavailable {:model (:model run) :message message})
    (record! system run :fail-run {:message (no-result (conj (vec (:unavailable run))
                                                             (str (:model run) ": " message)))}))
  :progress)

(defn- nudge!
  [system run]
  (let [[base-url password]
        (opencode-access system run)

        tool
        (:result-tool (platform/activity system (:activity run)))]
    (prompt! system run (workflow! system run) {:base-url base-url :password password
                                                :conversation (:conversation run) :model (:model run)
                                                :text (format nudge-text tool)})
    (record! system run :record-run-nudge nil)
    :progress))

(defn- await-result!
  [system run now]
  (cond
    (:submission run)
    (if (and (busy? system run)
             (< (seconds-since (:submitted-at run) now) submission-grace-seconds))
      :wait
      (finalize! system run))

    (< (seconds-since (or (:nudged-at run) (:status-at run)) now) idle-grace-seconds)
    :wait

    :else
    (let [state
          (try
            (conversation-state system run)
            (catch clojure.lang.ExceptionInfo e
              (if (:model-unavailable (ex-data e))
                (ex-message e)
                (throw e))))]
      (cond
        (string? state)
        (next-model! system run state)

        (= :busy state)
        (if (> (seconds-since (:status-at run) now) result-timeout-seconds)
          (throw (permanent "Timed out waiting for the agent's result"))
          :wait)

        (< (or (:nudges run) 0) max-nudges)
        (nudge! system run)

        :else
        (record! system run :fail-run {:message (no-result (:unavailable run))})))))

(defn- release-session!
  "Stops what a finished run leaves working: its sandbox, or on a shared
   server only its own conversation."
  [system run session-id]
  (let [session
        (sessions/get-session system session-id)

        stop?
        (and session
             (not (in-space? session))
             (case (:status run)
               :cancelled (not= "session" (some-> (:activity session) name))
               :completed (not (:interactive run))
               :failed (not (:interactive run))
               (not (:interactive run))))]
    (when stop?
      (sessions/stop-session! system session-id))
    (when (and session (in-space? session) (:conversation run) (contains? #{:cancelled :failed} (:status run)))
      (abort-quietly! system run))
    (record! system run :record-run-session-released nil)))

(defn- start-follow-up!
  [system run ci-config]
  (let [follow-up-workflow
        (or (definitions/workflow system (:tenant run) (:team-id run) (:on-failure ci-config))
            (throw (permanent (definitions/missing-workflow (:team-id run) (:on-failure ci-config)))))

        build-number
        (get-in run [:result :ci :build :number])

        run-id
        (uuid/named (str "ci-follow-up:" (:id run) ":" build-number))]
    (when-not (edd/run-state system run-id)
      (client/command (:settings system) {:cmd-id :start-run
                                          :id run-id
                                          :attrs (ci/failure-run system run ci-config follow-up-workflow)}))
    run-id))

(defn- after-finalize!
  [system run]
  (when-not (:interactive run)
    (when-not (:session-released run)
      (release-session! system run (:session-id run))))
  (let [workflow
        (definitions/workflow system (:tenant run) (:team-id run) (:workflow-id run))

        ci-config
        (when workflow (ci/follow-config workflow run))]
    (if ci-config
      (record! system run :follow-run-ci {:ci {:job (ci/job-name ci-config (get-in run [:result :pull-request]))
                                               :state "waiting"
                                               :build nil
                                               :timeout-minutes (:timeout-minutes ci-config)}})
      (record! system run :complete-run nil))
    :progress))

(defn ci-command
  "Polls that change what a run list shows (the state or the build) update
   the run's CI; the others only record the check."
  [current changes]
  (if (and (= (:state current) (:state changes))
           (= (get-in current [:build :number]) (get-in changes [:build :number])))
    :check-run-ci
    :update-run-ci))

(defn- follow-ci!
  [system run now]
  (let [workflow
        (definitions/workflow system (:tenant run) (:team-id run) (:workflow-id run))

        ci-config
        (merge (when workflow (ci/follow-config workflow run))
               (select-keys (get-in run [:result :ci]) [:timeout-minutes]))]
    (cond
      (nil? (:mcp-server ci-config))
      (record! system run :complete-run nil)

      (ci/timed-out? run ci-config now)
      (do
        (record! system run :update-run-ci {:ci {:state "timeout" :detail "Stopped waiting for the build"}})
        (record! system run :complete-run nil))

      (not (ci/poll-due? run now))
      :wait

      :else
      (let [changes
            (ci/poll system run ci-config)

            polled
            (update-in run [:result :ci] merge changes)]
        (record! system run (ci-command (get-in run [:result :ci]) changes) {:ci changes})
        (case (:state changes)
          "passed" (record! system run :complete-run nil)
          "failed" (do
                     (when (:on-failure ci-config)
                       (record! system run :update-run-ci
                                {:ci {:follow-up-run (start-follow-up! system polled ci-config)}}))
                     (record! system run :complete-run nil))
          :wait)))))

(defn notify!
  [system run]
  (let [team
        (definitions/team system (:tenant run) (:team-id run))

        webhook
        (get-in team [:notifications :webhook])

        wanted
        (set (map name (or (get-in team [:notifications :on]) ["completed" "failed"])))

        url
        (when (and webhook (contains? wanted (name (:status run))))
          (credentials/secret system (:tenant run) webhook))]
    (when url
      (let [settings
            (:settings system)

            link
            (str (config/public-url settings (:domain settings)) "/" (:tenant run) "/runs/" (:id run))

            verdict
            (get-in run [:result :review :verdict])

            text
            (str (:team-id run) "/" (:workflow-id run) " " (name (:status run))
                 (when verdict (str " (" verdict ")")) ": " link)]
        (try
          (http/request! {:method :post
                          :url url
                          :json {:text text
                                 :run {:id (str (:id run))
                                       :team_id (:team-id run)
                                       :workflow_id (:workflow-id run)
                                       :activity (:activity run)
                                       :status (name (:status run))
                                       :error (:error run)}}
                          :timeout-seconds 10})
          (catch Exception e
            (log/warn "Webhook for run" (:id run) "failed:" (ex-message e))))))))

(defn- session-of
  "The run's session; a run cancelled while preparing never recorded it, so
   its derived session is looked up."
  [system run]
  (or (:session-id run)
      (let [derived
            (session-id-for (:id run))]
        (when (sessions/get-session system derived)
          derived))))

(defn- housekeeping!
  [system run]
  (try
    (when-let [session-id
               (when-not (:session-released run)
                 (session-of system run))]
      (release-session! system run session-id))
    (catch Exception e
      (log/warn e "Releasing the session of run" (:id run) "failed")
      (record! system run :record-run-session-released nil)))
  (when (and (contains? #{:completed :failed} (:status run)) (not (:notified run)))
    (notify! system run)
    (record! system run :record-run-notified nil))
  :done)

(defn step!
  "Performs the next step of a run: :progress (look again), :wait or :done."
  [system run]
  (let [now
        (time/now)]
    (case (:status run)
      (:queued :preparing) (prepare! system run)
      :running (start-conversation! system run now)
      :awaiting-result (await-result! system run now)
      :finalizing (after-finalize! system run)
      :following-ci (follow-ci! system run now)
      (housekeeping! system run))))

(defn- permanent?
  [e]
  (let [{:keys [permanent status]}
        (ex-data e)]
    (or permanent
        (and (number? status) (< status 500)))))

(defn advance-once!
  [system run]
  (try
    (let [outcome
          (step! system run)]
      (when (and (pos? (or (:attempts run) 0)) (not (model/finished? run)))
        (record! system run :record-run-step-recovered nil))
      (if (keyword? outcome) outcome :progress))
    (catch Exception e
      (let [message
            (or (ex-message e) (str (class e)))]
        (log/warn e "Run" (:id run) "step" (:status run) "failed")
        (if (or (permanent? e) (>= (inc (or (:attempts run) 0)) step-attempts))
          (record! system run :fail-run {:message message})
          (record! system run :record-run-step-error {:step (:status run) :message message}))
        :wait))))

(defn advance!
  "Moves a run forward until it has to wait."
  [system run-id]
  (loop [passes 0]
    (let [current
          (edd/run-state system run-id)]
      (when (and current
                 (model/needs-work? current)
                 (< passes max-passes)
                 (= :progress (advance-once! system current)))
        (recur (inc passes))))))

(defonce ^:private in-flight
  (atom #{}))

(defn- claim!
  [run-id]
  (let [[before _]
        (swap-vals! in-flight conj run-id)]
    (not (contains? before run-id))))

(defn- advance-task
  [system run-id]
  (fn []
    (try
      (advance! system run-id)
      (catch Throwable t
        (log/error t "Advancing run failed" run-id))
      (finally
        (swap! in-flight disj run-id)))))

(defn execute!
  "The executor job: advances every run that needs work on the :runs/executor pool."
  [system]
  (doseq [{:keys [id]} (client/query (:settings system) {:query-id :list-pending-runs})
          :when (claim! id)]
    (try
      (.execute ^ExecutorService (:runs/executor system) ^Runnable (advance-task system id))
      (catch RejectedExecutionException _
        (swap! in-flight disj id)))))
