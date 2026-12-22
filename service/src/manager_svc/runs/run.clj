(ns manager-svc.runs.run
  "The run aggregate: a workflow run from :queued to :completed, :failed or
   :cancelled. People start, retry and cancel runs; the executor records each
   step it carries out with the :non-interactive lifecycle commands. Lifecycle
   commands on a finished run produce no event, so a step that races a cancel
   changes nothing.

   A run belongs to a team of a tenant (:tenant :team-id). People start runs
   in their own tenant; only the team's members (and the tenant's admins)
   see them. A team admin may also start a team-scoped session
   (:start-team-session): a platform-started run of an interactive workflow
   whose session belongs to the team, not to a person."
  (:require [clojure.string :as string]
            [edd.core :as edd]
            [edd.el.ctx :as el-ctx]
            [manager-svc.auth :as auth]
            [manager-svc.credentials.api :as credentials]
            [manager-svc.directory :as directory]
            [manager-svc.errors :as errors]
            [manager-svc.names :as names]
            [manager-svc.platform.api :as platform]
            [manager-svc.roles :as roles]
            [manager-svc.runs.definitions :as definitions]
            [manager-svc.runs.model :as model]
            [manager-svc.sessions.api :as sessions]
            [manager-svc.system :as system]
            [manager-svc.time :as time]))

(defn- running-sessions-of
  [tenant team-id]
  (when (and tenant team-id)
    {:query-id :count-running-sessions
     :tenant tenant
     :team-id team-id}))

(defn running-sessions-dep
  "The team's running session count, read before a person starts work in
   it, so the command itself stays pure. The platform's own runs are checked
   when the executor prepares their session."
  [ctx cmd]
  (running-sessions-of (roles/tenant-of ctx) (get-in cmd [:attrs :team-id])))

(defn retry-running-sessions-dep
  [ctx _cmd]
  (let [source
        (get-in ctx [:source :run])]
    (running-sessions-of (:tenant source) (:team-id source))))

(defn required-credentials-dep
  "Which credentials the team requires of the person starting work in it
   that they haven't added, read before the command."
  [ctx cmd]
  (credentials/required-credentials-dep ctx (roles/tenant-of ctx) (get-in cmd [:attrs :team-id])))

(defn retry-credentials-dep
  [ctx _cmd]
  (let [source
        (get-in ctx [:source :run])]
    (credentials/required-credentials-dep ctx (:tenant source) (:team-id source))))

(defn- workflow!
  [system tenant team-id workflow-id]
  (or (definitions/workflow system tenant team-id workflow-id)
      (errors/invalid! (definitions/missing-workflow team-id workflow-id))))

(defn- with-scm
  "The trigger of a run saying where its pull requests live (the workflow's
   options.scm, with the repository the run is for), so lists name them
   without reading the workflow."
  [trigger workflow repository]
  (if-let [scm
           (not-empty (select-keys (get-in workflow [:options :scm]) [:provider :repository :url :web-url]))]
    (assoc trigger :scm (cond-> scm repository (assoc :repository repository)))
    trigger))

(defn- repository!
  "The repository a run of a pull request workflow is for: 422 when the run
   names one its workflow doesn't cover, or names none where it must."
  [workflow inputs]
  (when-let [scm
             (get-in workflow [:options :scm])]
    (let [{:keys [repository error]}
          (platform/scm-repository scm (:repository inputs))]
      (when error
        (errors/invalid! error))
      repository)))

(defn created-event
  "The :run-created event of a new run; validates the workflow and inputs."
  [system id {:keys [tenant team-id workflow-id inputs trigger created-by platform-started session-visibility]}]
  (when-not (string? tenant)
    (errors/invalid! "A run needs a tenant"))
  (let [workflow
        (workflow! system tenant team-id workflow-id)

        {:keys [value errors]}
        (platform/validate-inputs system (:activity workflow) inputs (:options workflow))

        _
        (when (seq errors)
          (errors/invalid! (string/join "; " errors)))

        repository
        (repository! workflow value)

        stamp
        (time/now)]
    {:event-id :run-created
     :id id
     :attrs (cond-> {:tenant tenant
                     :team-id team-id
                     :workflow-id workflow-id
                     :activity (:activity workflow)
                     :trigger (with-scm trigger workflow repository)
                     :inputs value
                     :created-by created-by
                     :platform-started (boolean platform-started)
                     :at stamp}
              session-visibility (assoc :session-visibility session-visibility)
              (:project workflow) (assoc :project (:project workflow)))}))

(defn- ensure-new!
  [ctx]
  (when (:status (el-ctx/get-aggregate ctx))
    (errors/fail! 409 "Run already exists")))

(defn platform-start
  "What the platform starts: a run on its own (team credentials), or one
   continuing the run of :person, which then acts for that person."
  [{:keys [person created-by] :as attrs}]
  (let [person
        (when (names/person-name? person) person)]
    (merge {:trigger {:type "manual"}}
           (dissoc attrs :person)
           {:created-by (or person created-by auth/platform-user)
            :platform-started (nil? person)})))

(defn- limit-checked!
  [ctx system tenant team-id]
  (when-let [limit-error
             (sessions/session-limit-error system tenant team-id (get-in ctx [:running-sessions :count] 0))]
    (errors/invalid! limit-error)))

(defn member!
  "Fails unless caller works in team-id of their tenant: 403 with the reason
   for a team of the tenant they aren't in, 404 for a team it doesn't have."
  [system caller team-id]
  (let [tenant
        (:tenant caller)]
    (cond
      (roles/member? caller tenant team-id)
      nil

      (definitions/team system tenant team-id)
      (errors/forbidden! (str "Only members of " team-id " can work in it. Ask an admin of " team-id
                              " or your tenant admin to add you."))

      :else
      (errors/not-found! "Team not found"))))

(def person-visibilities
  "Who may see the session of a run a person starts; without one the
   workflow's visibility decides."
  #{:private :team :tenant})

(defn start-run
  [ctx {:keys [id attrs]}]
  (ensure-new! ctx)
  (let [system
        (system/of ctx)

        {:keys [team-id workflow-id]}
        attrs]
    (if (auth/platform? ctx)
      (created-event system id (platform-start attrs))
      (let [user
            (auth/user-id ctx)

            tenant
            (roles/tenant-of ctx)

            _
            (member! system (roles/caller ctx) team-id)

            workflow
            (workflow! system tenant team-id workflow-id)

            _
            (when (and (:space workflow) (= :private (some-> (:visibility attrs) keyword)))
              (errors/invalid! (str "This workflow works in the shared space " (:space workflow)
                                    ": everyone who sees the space sees its runs, so one can't be private")))

            _
            (credentials/require-credentials! (:missing-credentials ctx))

            _
            (limit-checked! ctx system tenant team-id)

            trigger
            {:type "manual" :by user}]
        (created-event system id {:tenant tenant
                                  :team-id team-id
                                  :workflow-id workflow-id
                                  :inputs (:inputs attrs)
                                  :trigger trigger
                                  :created-by user
                                  :session-visibility (some-> (:visibility attrs) keyword person-visibilities)})))))

(def session-visibilities
  #{:team :tenant})

(defn start-team-session
  "A team admin opens a session in the team's scope: a platform-started run
   of an interactive workflow, so the session works with the team's
   credentials and only team members may work in it."
  [ctx {:keys [id attrs]}]
  (ensure-new! ctx)
  (let [system
        (system/of ctx)

        tenant
        (roles/tenant-of ctx)

        {:keys [team-id workflow-id inputs visibility]}
        attrs

        _
        (roles/require-team-admin! ctx tenant team-id)

        workflow
        (workflow! system tenant team-id workflow-id)

        _
        (when-not (:interactive (platform/activity system (:activity workflow)))
          (errors/invalid! (str "Workflow " workflow-id " is not interactive: team sessions need an interactive workflow")))

        _
        (credentials/require-credentials! (:missing-credentials ctx))

        _
        (limit-checked! ctx system tenant team-id)]
    (created-event system id {:tenant tenant
                              :team-id team-id
                              :workflow-id workflow-id
                              :inputs (or inputs {})
                              :trigger {:type "team_session" :by (auth/user-id ctx)}
                              :created-by auth/platform-user
                              :platform-started true
                              :session-visibility (or (some-> visibility keyword session-visibilities) :team)})))

(defn visible!
  "The run when the caller is a member of its team (or an admin of its
   tenant); 403 for someone else of its tenant, 404 for other tenants."
  [caller run]
  (cond
    (not (and (:status run) (roles/same-tenant? caller (:tenant run))))
    (errors/not-found! "Run not found")

    (not (roles/member? caller (:tenant run) (:team-id run)))
    (errors/forbidden! (str "Only members of " (:team-id run) " can see its runs. Ask an admin of " (:team-id run)
                            " or your tenant admin to add you."))

    :else run))

(defn retry-run
  [ctx {:keys [id]}]
  (ensure-new! ctx)
  (let [system
        (system/of ctx)

        user
        (auth/user-id ctx)

        source
        (visible! (roles/caller ctx) (get-in ctx [:source :run]))]
    (when-not (model/finished? source)
      (errors/fail! 409 "Run is still active; cancel it before running it again"))
    (credentials/require-credentials! (:missing-credentials ctx))
    (limit-checked! ctx system (:tenant source) (:team-id source))
    (created-event system id {:tenant (:tenant source)
                              :team-id (:team-id source)
                              :workflow-id (:workflow-id source)
                              :inputs (:inputs source)
                              :trigger (assoc (:trigger source) :retry-of (:id source) :by user)
                              :created-by user
                              :session-visibility (when-not (model/platform-created? source)
                                                    (:session-visibility source))})))

(defn cancel-run
  [ctx {:keys [id]}]
  (let [caller
        (roles/caller ctx)

        user
        (auth/user-id ctx)

        run
        (visible! caller (el-ctx/get-aggregate ctx))]
    (when (and (not= user (:created-by run))
               (not (roles/team-admin? caller (:tenant run) (:team-id run))))
      (errors/forbidden! "Only the run's creator or a team admin can do that"))
    (when (model/finished? run)
      (errors/fail! 409 (str "Run is already " (name (:status run)))))
    {:event-id :run-cancelled
     :id id
     :attrs {:by user :at (time/now)}}))

(defn- lifecycle
  "A :non-interactive command producing event-id with the command's attrs,
   unless the run is finished (or missing)."
  [event-id & {:keys [when-finished]}]
  (fn [ctx {:keys [id attrs]}]
    (let [run
          (el-ctx/get-aggregate ctx)]
      (when (and (:status run)
                 (or when-finished (not (model/finished? run))))
        {:event-id event-id
         :id id
         :attrs (assoc (or attrs {}) :at (time/now))}))))

(defn submit-result
  [ctx {:keys [id attrs]}]
  (let [run
        (el-ctx/get-aggregate ctx)]
    (cond
      (not (contains? #{:running :awaiting-result} (:status run)))
      (errors/fail! 409 "No run is waiting for a result from this session; nothing was submitted")

      (:submission run)
      (errors/fail! 409 "A result was already submitted for this run")

      :else
      {:event-id :run-result-submitted
       :id id
       :attrs (assoc (select-keys attrs [:tool :payload]) :at (time/now))})))

(defn- touched
  [run {:keys [attrs]}]
  (assoc run :updated-at (:at attrs)))

(defn- transition
  [run event status]
  (assoc (touched run event)
         :status status
         :status-at (get-in event [:attrs :at])
         :attempts 0
         :last-step-error nil))

(defn- apply-created
  [_run {:keys [attrs] :as event}]
  (merge (transition {} event :queued)
         (dissoc attrs :at)
         {:session-id nil
          :error nil
          :result nil
          :created-at (:at attrs)
          :model-index 0
          :nudges 0
          :unavailable []
          :posted-comments []}))

(defn- apply-preparing
  [run event]
  (transition run event :preparing))

(defn- apply-session
  [run {:keys [attrs] :as event}]
  (merge (transition run event :running)
         (select-keys attrs [:session-id :interactive :models])))

(defn- apply-conversation
  [run {:keys [attrs] :as event}]
  (let [moved
        (if (:interactive run)
          (touched run event)
          (transition run event :awaiting-result))]
    (assoc moved
           :conversation (:conversation attrs)
           :model (:model attrs)
           :nudges 0
           :nudged-at nil)))

(defn- apply-nudge
  [run {:keys [attrs] :as event}]
  (assoc (touched run event)
         :nudges (inc (or (:nudges run) 0))
         :nudged-at (:at attrs)))

(defn- apply-model-unavailable
  [run {:keys [attrs] :as event}]
  (assoc (transition run event :running)
         :model-index (inc (or (:model-index run) 0))
         :conversation nil
         :unavailable (conj (vec (:unavailable run)) (str (:model attrs) ": " (:message attrs)))))

(defn- apply-submitted
  [run {:keys [attrs] :as event}]
  (assoc (touched run event)
         :submission (select-keys attrs [:tool :payload])
         :submitted-at (:at attrs)))

(defn- apply-comment-posted
  [run {:keys [attrs] :as event}]
  (update (touched run event)
          :posted-comments
          (fnil conj [])
          (select-keys attrs [:key :comment-id])))

(defn- apply-outcome
  [run {:keys [attrs] :as event}]
  (update (touched run event)
          :result
          merge
          (dissoc attrs :at)))

(defn- apply-finalized
  [run {:keys [attrs] :as event}]
  (assoc (transition run event :finalizing)
         :result (merge (:result run) (:result attrs))
         :error nil))

(defn- apply-session-released
  [run event]
  (assoc (touched run event) :session-released true))

(defn- apply-ci-followed
  [run {:keys [attrs] :as event}]
  (assoc-in (transition run event :following-ci)
            [:result :ci]
            (assoc (:ci attrs) :started-at (:at attrs) :checked-at (:at attrs))))

(defn- apply-step-recovered
  [run event]
  (assoc (touched run event) :attempts 0 :last-step-error nil))

(defn- apply-ci-updated
  [run {:keys [attrs] :as event}]
  (update-in (touched run event)
             [:result :ci]
             merge
             (:ci attrs)
             {:checked-at (:at attrs)}))

(defn- apply-completed
  [run event]
  (assoc (transition run event :completed)
         :result (or (:result run) {:session-id (:session-id run)})))

(defn- apply-failed
  [run {:keys [attrs] :as event}]
  (let [message
        (str (:message attrs))]
    (assoc (transition run event :failed)
           :error (subs message 0 (min 4000 (count message))))))

(defn- apply-cancelled
  [run {:keys [attrs] :as event}]
  (assoc (transition run event :cancelled)
         :error (str "Cancelled by " (:by attrs))
         :cancelled-by (:by attrs)))

(defn- apply-step-error
  [run {:keys [attrs] :as event}]
  (assoc (touched run event)
         :attempts (inc (or (:attempts run) 0))
         :last-step-error (select-keys attrs [:step :message :at])))

(defn- apply-notified
  [run event]
  (assoc (touched run event) :notified true))

(def lifecycle-commands
  [[:mark-run-preparing :run-preparing apply-preparing]
   [:record-run-session :run-session-created apply-session]
   [:record-run-conversation :run-conversation-started apply-conversation]
   [:record-run-nudge :run-nudged apply-nudge]
   [:record-model-unavailable :run-model-unavailable apply-model-unavailable]
   [:record-review-comment :run-review-comment-posted apply-comment-posted]
   [:record-run-outcome :run-outcome-recorded apply-outcome]
   [:finalize-run :run-finalized apply-finalized]
   [:follow-run-ci :run-ci-followed apply-ci-followed]
   [:update-run-ci :run-ci-updated apply-ci-updated]
   [:check-run-ci :run-ci-checked apply-ci-updated]
   [:record-run-step-recovered :run-step-recovered apply-step-recovered]
   [:complete-run :run-completed apply-completed]
   [:fail-run :run-failed apply-failed]
   [:record-run-step-error :run-step-failed apply-step-error]])

(def after-finish-commands
  [[:record-run-session-released :run-session-released apply-session-released]
   [:record-run-notified :run-notified apply-notified]])

(def ^:private id-command
  [:map [:id uuid?]])

(defn source-dep
  "Wrapped as {:run}: edd treats a dependency answer with :error as failed."
  [_deps cmd]
  {:query-id :get-run-source
   :run-id (get-in cmd [:attrs :source-id])})

(def unlisted-events
  "Events that change nothing a run list shows."
  #{:run-nudged :run-step-failed :run-step-recovered :run-review-comment-posted :run-ci-checked})

(def event-ids
  (into #{:run-created :run-cancelled :run-result-submitted}
        (comp (map second) (remove unlisted-events))
        (concat lifecycle-commands after-finish-commands)))

(defn directory-rows
  "A run is listed in its team's directory and in that of the person it acts for."
  [run]
  (let [row
        (model/row run)

        person
        (model/person run)]
    (cond-> [(directory/upsert (directory/team (:tenant run) (:team-id run)) :runs row)]
      person (conj (directory/upsert (directory/user person) :runs row)))))

(defn register
  [ctx]
  (let [with-user-commands
        (-> ctx
            (edd/reg-cmd :start-run start-run
                         :consumes [:map
                                    [:id uuid?]
                                    [:attrs [:map
                                             [:team-id :string]
                                             [:workflow-id :string]
                                             [:visibility {:optional true}
                                              [:maybe [:enum :private :team :tenant "private" "team" "tenant"]]]]]]
                         :deps [:running-sessions running-sessions-dep
                                :missing-credentials required-credentials-dep]
                         :auth {:role [:user :non-interactive]})
            (edd/reg-cmd :start-team-session start-team-session
                         :consumes [:map
                                    [:id uuid?]
                                    [:attrs [:map
                                             [:team-id :string]
                                             [:workflow-id :string]
                                             [:visibility {:optional true} [:maybe [:enum :team :tenant "team" "tenant"]]]]]]
                         :deps [:running-sessions running-sessions-dep
                                :missing-credentials required-credentials-dep]
                         :auth roles/people)
            (edd/reg-cmd :retry-run retry-run
                         :consumes [:map [:id uuid?] [:attrs [:map [:source-id uuid?]]]]
                         :deps [:source source-dep
                                :missing-credentials retry-credentials-dep
                                :running-sessions retry-running-sessions-dep]
                         :auth roles/people)
            (edd/reg-cmd :cancel-run cancel-run
                         :consumes id-command
                         :auth roles/people)
            (edd/reg-cmd :submit-run-result submit-result
                         :consumes id-command
                         :auth roles/platform-only)
            (edd/reg-event :run-created apply-created)
            (edd/reg-event :run-cancelled apply-cancelled)
            (edd/reg-event :run-result-submitted apply-submitted))

        with-lifecycle
        (reduce (fn [acc [cmd-id event-id apply-fn]]
                  (-> acc
                      (edd/reg-cmd cmd-id (lifecycle event-id)
                                   :consumes id-command
                                   :auth roles/platform-only)
                      (edd/reg-event event-id apply-fn)))
                with-user-commands
                lifecycle-commands)]
    (directory/reg-rows
     (reduce (fn [acc [cmd-id event-id apply-fn]]
               (-> acc
                   (edd/reg-cmd cmd-id (lifecycle event-id :when-finished true)
                                :consumes id-command
                                :auth roles/platform-only)
                   (edd/reg-event event-id apply-fn)))
             with-lifecycle
             after-finish-commands)
     event-ids
     directory-rows)))
