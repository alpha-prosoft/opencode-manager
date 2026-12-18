(ns manager-svc.workers-test
  (:require [clojure.test :refer [deftest is]]
            [manager-svc.workers :as workers])
  (:import [java.util.concurrent CountDownLatch Executors TimeUnit]))

(deftest a-job-never-overlaps-itself-and-reruns-for-calls-during-a-run
  (let [active
        (atom 0)

        overlaps
        (atom 0)

        runs
        (atom 0)

        started
        (CountDownLatch. 1)

        release
        (CountDownLatch. 1)

        job
        {:id :test
         :run (fn [_]
                (when (> (swap! active inc) 1)
                  (swap! overlaps inc))
                (swap! runs inc)
                (.countDown started)
                (.await release 5 TimeUnit/SECONDS)
                (swap! active dec))}

        runnable
        (workers/serialized {} job (atom :idle))

        pool
        (Executors/newFixedThreadPool 4)]
    (.submit pool ^Runnable runnable)
    (.await started 5 TimeUnit/SECONDS)
    (dotimes [_ 3]
      (.submit pool ^Runnable runnable))
    (Thread/sleep 100)
    (.countDown release)
    (.shutdown pool)
    (.awaitTermination pool 5 TimeUnit/SECONDS)
    (is
     (= 0
        @overlaps))
    (is
     (= 2
        @runs))))

(deftest what-a-job-did-last-is-recorded
  (let [clock
        (atom 1000)

        job
        {:id (keyword (str "recorded-" (random-uuid)))
         :interval-seconds 60
         :run (fn [fail?]
                (swap! clock + 250)
                (when fail?
                  (throw (ex-info "boom /srv/secret/path" {}))))}

        view
        #(with-redefs [workers/now-ms (fn [] @clock)]
           (#'workers/run-once % job)
           (workers/job-view job (get @@#'workers/records (:id job)) @clock))

        succeeded
        (view false)

        failed
        (view true)

        recovered
        (view false)]
    (is
     (= {:state :ok :runs 1 :failures 0 :last-duration-ms 250 :next-run 61250}
        (select-keys succeeded [:state :runs :failures :last-duration-ms :next-run :error-message])))
    (is
     (= {:state :failed :runs 2 :failures 1 :error-message workers/failed-message}
        (select-keys failed [:state :runs :failures :error-message])))
    (is
     (= {:state :ok :runs 3 :failures 1}
        (select-keys recovered [:state :runs :failures :error-message])))))

(deftest a-run-that-takes-far-too-long-is-stuck
  (let [job
        {:id :slow :interval-seconds 60}]
    (is
     (= [:waiting :running :stuck :stuck]
        (mapv #(:state (workers/job-view job %1 %2))
              [nil {:running-since 0} {:running-since 0} {:running-since 0 :last-result :ok}]
              [0 (* 4 60 1000) (inc (* 5 60 1000)) (* 60 60 1000)])))
    (is
     (= :running
        (:state (workers/job-view {:id :sync :interval-seconds 600} {:running-since 0} (* 20 60 1000)))))))
