(ns manager-svc.workers
  "Background jobs replacing the Temporal worker. A job is

     {:id :sync :interval-seconds 600 :initial-delay-seconds 5 :run (fn [system])
      :reactive true}

   Reactive jobs also run right after a command arrives from outside: the UI,
   an edge endpoint, a result tool, a webhook or a fired trigger (`kick!`),
   so commands stay pure state changes and jobs carry out the side effects
   (start a sandbox, run an agent) without waiting for the next interval.

   Jobs run on a scheduled pool; a failing run is logged and retried at the
   next interval. A job never runs twice at once: a kick or tick that comes
   while it runs makes it run once more afterwards. State lives in edd
   aggregates, so a job only reconciles.

   What each job did last is kept in the process (jobs): when it ran, how
   long, whether it failed and with which message, and whether a run is
   taking so long that it counts as stuck."
  (:require [clojure.tools.logging :as log])
  (:import [java.util.concurrent Executors ScheduledExecutorService TimeUnit]))

(defonce ^:private records
  (atom {}))

(defn now-ms
  []
  (System/currentTimeMillis))

(def failed-message
  "The run failed; the manager's log says why")

(defn- failure
  "What people read of a failed run: the message of an error the code wrote
   itself. Anything else may name server paths or hosts, so it is only logged."
  [^Throwable t]
  (or (:message (ex-data t)) failed-message))

(defn- recorded!
  [id f & args]
  (apply swap! records update id f args))

(defn- run-once
  [system {:keys [id run]}]
  (let [started
        (now-ms)]
    (recorded! id assoc :running-since started)
    (try
      (run system)
      (recorded! id #(-> %
                         (dissoc :running-since :error-message)
                         (assoc :last-started started :last-finished (now-ms) :last-result :ok)
                         (update :runs (fnil inc 0))))
      (catch Throwable t
        (log/error t "Job failed" id)
        (recorded! id #(-> %
                           (dissoc :running-since)
                           (assoc :last-started started :last-finished (now-ms) :last-result :failed
                                  :error-message (failure t) :last-failed (now-ms))
                           (update :runs (fnil inc 0))
                           (update :failures (fnil inc 0))))))))

(def stuck-after-intervals
  "A run longer than this many of its job's intervals is shown as stuck."
  3)

(def stuck-at-least-ms
  (* 5 60 1000))

(defn- state-of
  [{:keys [interval-seconds]} {:keys [running-since last-result]} now]
  (let [limit
        (max stuck-at-least-ms (* stuck-after-intervals 1000 (or interval-seconds 0)))]
    (cond
      (and running-since (> (- now running-since) limit)) :stuck
      running-since :running
      (= :failed last-result) :failed
      (= :ok last-result) :ok
      :else :waiting)))

(defn job-view
  "What the Jobs page shows of a job and what was recorded of its runs
   (times as epoch milliseconds)."
  [job record now]
  (into {:id (:id job)
         :interval-seconds (:interval-seconds job)
         :reactive (boolean (:reactive job))
         :state (state-of job record now)
         :runs (:runs record 0)
         :failures (:failures record 0)}
        (remove (comp nil? val))
        {:running-since (:running-since record)
         :last-started (:last-started record)
         :last-finished (:last-finished record)
         :last-duration-ms (when (and (:last-started record) (:last-finished record))
                             (- (:last-finished record) (:last-started record)))
         :last-failed (:last-failed record)
         :error-message (:error-message record)
         :next-run (when (and (:last-finished record) (:interval-seconds job) (not (:running-since record)))
                     (+ (:last-finished record) (* 1000 (:interval-seconds job))))}))

(defn- finished?
  "Leaves :running unless another run was asked for meanwhile."
  [state]
  (= :idle (swap! state {:running :idle :again :running})))

(defn serialized
  "The job as a Runnable that never overlaps itself; state is an atom
   holding :idle, :running or :again."
  [system job state]
  (fn []
    (when (= :running (swap! state {:idle :running :running :again :again :again}))
      (loop []
        (run-once system job)
        (when-not (finished? state)
          (recur))))))

(defonce ^:private running
  (atom nil))

(defn kick!
  "Runs every reactive job now (or only the job job-id), once per kick, on
   the job pool."
  ([]
   (kick! nil))
  ([job-id]
   (when-let [{:keys [pool runnables jobs]}
              @running]
     (doseq [job jobs
             :when (if job-id (= job-id (:id job)) (:reactive job))]
       (.submit ^ScheduledExecutorService pool ^Runnable (get runnables (:id job)))))))

(defn jobs
  "[job-view] of the jobs this process runs, in the order they were started."
  []
  (let [recorded
        @records

        now
        (now-ms)]
    (mapv #(job-view % (get recorded (:id %)) now) (:jobs @running))))

(defn known?
  [job-id]
  (boolean (some #(= job-id (:id %)) (:jobs @running))))

(defn start
  [system jobs]
  (let [pool
        (Executors/newScheduledThreadPool (max 2 (count jobs)))

        runnables
        (into {} (map (fn [job] [(:id job) (serialized system job (atom :idle))])) jobs)]
    (reset! running {:pool pool :jobs jobs :runnables runnables})
    (doseq [{:keys [id interval-seconds initial-delay-seconds]} jobs]
      (.scheduleWithFixedDelay ^ScheduledExecutorService pool
                               ^Runnable (get runnables id)
                               (long (or initial-delay-seconds 5))
                               (long interval-seconds)
                               TimeUnit/SECONDS))
    (log/info "Workers started" (mapv :id jobs))
    pool))

(defn stop
  [^ScheduledExecutorService pool]
  (reset! running nil)
  (.shutdownNow pool))
