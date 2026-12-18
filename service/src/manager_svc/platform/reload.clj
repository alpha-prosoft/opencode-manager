(ns manager-svc.platform.reload
  "Configuration that changes while the manager runs. The claims parser
   file and the tenants file are read again when they change; this job
   syncs tenants that appear in the tenants file right away, and operators
   reload everything now with

     POST /api/admin/reload-config

   which answers what happened to each: {:claims-parser :tenants
   :identity-provider {:discovery :keys}} with {:status reloaded|failed
   :error} (:identity-provider is nil in login mode), and :new-tenants. A failed reload keeps the last good version.
   Tenants removed from the file are no longer synced; their data stays.

   Operators also see the manager's own jobs here, and run one now:

     GET  /api/admin/jobs            {:jobs [{:id :state :last-started ...}]}
     POST /api/admin/jobs/<id>/run   202"
  (:require [clojure.tools.logging :as log]
            [manager-svc.claims :as claims]
            [manager-svc.errors :as errors]
            [manager-svc.http :as http]
            [manager-svc.idp :as idp]
            [manager-svc.platform.api :as api]
            [manager-svc.platform.tenants :as tenants]
            [manager-svc.roles :as roles]
            [manager-svc.workers :as workers]))

(defn- configured-names
  [system]
  (set (map :name (tenants/current (:settings system)))))

(defn sync-new-tenants!
  "Syncs the configured tenants that were not configured at the last call;
   the first call only remembers them (the startup sync covers those).
   Returns their names; one that fails to sync is logged and left to the
   next sync, the others still sync."
  [system]
  (let [seen
        (:platform/configured-tenants system)

        names
        (configured-names system)

        [before _]
        (swap-vals! seen (constantly names))

        added
        (when before (sort (remove before names)))]
    (doseq [tenant-name added]
      (try
        (api/sync-tenant! system tenant-name)
        (catch Exception e
          (log/warn e "Sync of new tenant failed" tenant-name))))
    (vec added)))

(defn reload-config!
  [{:keys [settings] :as system}]
  (let [outcomes
        {:claims-parser (claims/reload! settings)
         :tenants (tenants/reload! settings)
         :identity-provider (idp/reload-keys! settings)}]
    (assoc outcomes :new-tenants (sync-new-tenants! system))))

(defn handler
  [system {:keys [identity]}]
  (when-not (roles/operator? identity)
    (errors/forbidden! roles/operators-only))
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (http/write-json (reload-config! system))})

(defn- operator!
  [identity]
  (when-not (roles/operator? identity)
    (errors/forbidden! roles/operators-only)))

(defn jobs-handler
  "The manager's own jobs and what each did last, for operators."
  [_system {:keys [identity]}]
  (operator! identity)
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (http/write-json {:jobs (workers/jobs)})})

(def ^:private run-job-pattern
  #"^/api/admin/jobs/([a-z0-9-]+)/run$")

(defn- job-to-run
  [path]
  (some-> (re-matches run-job-pattern (str path)) second keyword))

(defn run-job-handler
  "Runs one job now; it never overlaps a run already under way."
  [_system {:keys [identity path]}]
  (operator! identity)
  (let [job-id
        (job-to-run path)]
    (when-not (workers/known? job-id)
      (errors/not-found! "Job not found"))
    (workers/kick! job-id)
    {:status 202
     :headers {"Content-Type" "application/json"}
     :body (http/write-json {:id job-id})}))

(def routes
  [{:method :post :path "/api/admin/reload-config" :caller :person :handler handler}
   {:method :get :path "/api/admin/jobs" :caller :person :handler jobs-handler}
   {:method :post :prefix "/api/admin/jobs/" :match #(job-to-run (:path %)) :caller :person :handler run-job-handler}])

(defn worker
  [system]
  {:id :config-reload
   :interval-seconds (max 1 (get-in system [:settings :config-reload-seconds] 10))
   :initial-delay-seconds 0
   :run sync-new-tenants!})
