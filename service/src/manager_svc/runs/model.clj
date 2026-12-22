(ns manager-svc.runs.model
  "Run statuses and the shapes the UI reads (Run, RunOutcome, RunDetail in
   manager/ui/src/api.ts, kebab-case)."
  (:require [manager-svc.sessions.api :as sessions]))

(def active-statuses
  [:queued :preparing :running :awaiting-result :finalizing :following-ci])

(def finished-statuses
  [:completed :failed :cancelled])

(defn finished?
  [run]
  (contains? (set finished-statuses) (:status run)))

(defn active?
  [run]
  (contains? (set active-statuses) (:status run)))

(defn platform-created?
  "True for a run the platform started on its own (a webhook, the automation API, a
   follow-up of such a run): it works with team credentials."
  [run]
  (true? (:platform-started run)))

(defn person
  "The person a run acts for, nil when the platform started it."
  [run]
  (when-not (platform-created? run)
    (:created-by run)))

(defn credential-scope
  "Whose credentials a run works with: its person's (when allowed), its
   team's and its tenant's."
  [run]
  {:tenant (:tenant run)
   :team-id (:team-id run)
   :user (person run)})

(def run-keys
  [:id :tenant :team-id :workflow-id :activity :status :trigger :inputs :session-id
   :created-by :platform-started :created-at :cancelled-by :session-visibility :project])

(defn outcome
  "The few facts a run list shows: the pull request, its build, or the review verdict."
  [result]
  (let [pull-request
        (:pull-request result)

        ci
        (:ci result)

        verdict
        (get-in result [:review :verdict])

        facts
        (cond-> {}
          pull-request (assoc :pull-request (select-keys pull-request [:id :url :draft :updated]))
          ci (assoc :build {:state (:state ci)
                            :number (get-in ci [:build :number])
                            :follow-up-run (:follow-up-run ci)})
          verdict (assoc :verdict verdict))]
    (not-empty facts)))

(defn scm-provider
  "The SCM provider of the run's pull request: where it delivered one, else
   where its trigger found one."
  [run]
  (some-> (or (get-in run [:result :pull-request :provider])
              (get-in run [:trigger :scm :provider]))
          name
          keyword))

(defn summary
  "What a run list shows. The run's error is :error-message: edd answers a
   query result holding :error as an error."
  [run workflow-name]
  (assoc (select-keys run run-keys)
         :scm-provider (scm-provider run)
         :error-message (:error run)
         :has-result (boolean (seq (:result run)))
         :outcome (outcome (:result run))
         :workflow-name (or workflow-name (:workflow-id run))))

(defn needs-work?
  "Active runs, and finished ones whose session or notification is still due."
  [run]
  (or (active? run)
      (and (finished? run)
           (or (and (:session-id run) (not (:session-released run)))
               (and (contains? #{:completed :failed} (:status run))
                    (not (:notified run)))))))

(defn row
  "A run's directory row: what a run list shows, without the workflow name."
  [run]
  (assoc (dissoc (summary run nil) :workflow-name)
         :needs-work (needs-work? run)
         :version (:version run)))

(defn listed
  "What a run list shows of a directory row."
  [row workflow-name]
  (assoc (dissoc row :needs-work :version)
         :workflow-name (or workflow-name (:workflow-id row))))

(defn detail
  [run workflow-name session usage]
  (assoc (summary run workflow-name)
         :result (:result run)
         :session session
         :usage usage))

(defn space-session-id
  "The one session of a space, whatever run reaches it first: of a team's
   space, or of one the tenant opens to several teams."
  ([tenant team-id space-id]
   (sessions/space-session-id tenant team-id space-id))
  ([tenant {:keys [id level] host :team}]
   (sessions/space-session-id tenant (when-not (= :tenant level) host) id)))

(defn root-run-id
  "The first run of the chain a run continues (a pull request's reviews,
   one per push), or the run's own id."
  [run]
  (or (get-in run [:trigger :root]) (str (:id run))))
