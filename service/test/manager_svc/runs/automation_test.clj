(ns manager-svc.runs.automation-test
  (:require [clojure.test :refer [deftest is testing]]
            [lambda.util :as util]
            [manager-svc.client :as client]
            [manager-svc.credentials.api :as credentials]
            [manager-svc.edge.listener :as listener]
            [manager-svc.platform.api :as platform]
            [manager-svc.runs.automation :as automation]
            [manager-svc.runs.definitions :as definitions]
            [manager-svc.runs.edd :as runs-edd]
            [manager-svc.sessions.api :as sessions]
            [manager-svc.test-support :as support]
            [manager-svc.workers :as workers])
  (:import [java.io ByteArrayInputStream]
           [java.nio.charset StandardCharsets]))

(def system
  {:settings support/settings})

(def tenant-spec
  {:api-clients [{:id "poller" :secret "POLLER_TOKEN" :teams ["devops"]}
                 {:id "ci" :secret "CI_TOKEN" :teams "*"}]})

(def secrets
  {"POLLER_TOKEN" "poller-secret" "CI_TOKEN" "ci-secret"})

(defn- request
  [method path token & {:keys [body idempotency-key]}]
  {:method method
   :path path
   :headers (cond-> {"content-type" "application/json"}
              token (assoc "authorization" (str "Bearer " token))
              idempotency-key (assoc "idempotency-key" idempotency-key))
   :body (ByteArrayInputStream. (.getBytes (str body) StandardCharsets/UTF_8))})

(defn- answer
  "[status body] of the listener's answer, with runs kept in the atom."
  [runs request]
  (with-redefs [platform/tenant-spec (fn [_ tenant] (when (= "acme" tenant) tenant-spec))
                credentials/secret (fn [_ _ secret-name] (get secrets secret-name))
                client/command (fn [_ {:keys [id attrs]}]
                                 (when (contains? @runs id)
                                   (throw (ex-info "Run already exists" {:status 409 :message "Run already exists"})))
                                 (swap! runs assoc id (assoc attrs :id id :status :queued)))
                runs-edd/run-state (fn [_ run-id] (get @runs run-id))
                definitions/workflow (fn [_ _ _ workflow-id] {:id workflow-id :space (when (= "review" workflow-id) "reviews")})
                sessions/get-session (constantly nil)
                workers/kick! (constantly nil)]
    (let [{:keys [status body]}
          (try
            (listener/answer system {:routes automation/routes} request)
            (catch clojure.lang.ExceptionInfo e
              (listener/refusal request e)))]
      [status (util/to-edn body)])))

(def start-path
  "/api/v1/acme/teams/devops/workflows/review/runs")

(deftest a-client-starts-a-run-as-the-platform
  (let [runs
        (atom {})

        [status body]
        (answer runs (request :post start-path "poller-secret" :body "{\"inputs\": {\"pull_request\": 12}}"))

        run
        (get @runs (parse-uuid (:run-id body)))]
    (is
     (= 202
        status))
    (is
     (= {:tenant "acme"
         :team-id "devops"
         :workflow-id "review"
         :inputs {:pull_request 12}
         :trigger {:type "api" :client "poller"}
         :created-by "platform:api"}
        (select-keys run [:tenant :team-id :workflow-id :inputs :trigger :created-by])))))

(deftest an-idempotency-key-starts-one-run
  (let [runs
        (atom {})

        send
        #(answer runs (request :post start-path "poller-secret" :body "{}" :idempotency-key %))

        [first-status first-body]
        (send "acme/infrastructure#12")

        [second-status second-body]
        (send "acme/infrastructure#12")

        [other-status _]
        (send "acme/infrastructure#13")]
    (is
     (= [202 200 202]
        [first-status second-status other-status]))
    (is
     (= (:run-id first-body)
        (:run-id second-body)))
    (is
     (= {:existing true :status "queued"}
        (select-keys second-body [:existing :status])))
    (is
     (= 2
        (count @runs)))
    (testing "another client's same key is another run"
      (let [[status body]
            (answer runs (request :post start-path "ci-secret" :body "{}" :idempotency-key "acme/infrastructure#12"))]
        (is
         (= 202
            status))
        (is
         (not= (:run-id first-body)
               (:run-id body)))))))

(deftest who-may-not
  (let [runs
        (atom {})]
    (testing "no token, a wrong one, another tenant's or an unknown tenant: 401 alike"
      (is
       (= [401 401 401]
          [(first (answer runs (request :post start-path nil :body "{}")))
           (first (answer runs (request :post start-path "guess" :body "{}")))
           (first (answer runs (request :post "/api/v1/globex/teams/devops/workflows/review/runs" "poller-secret"
                                        :body "{}")))])))
    (testing "a team the client isn't granted"
      (is
       (= 403
          (first (answer runs (request :post "/api/v1/acme/teams/payments/workflows/review/runs" "poller-secret"
                                       :body "{}"))))))
    (testing "a body that is no object"
      (is
       (= 422
          (first (answer runs (request :post start-path "poller-secret" :body "[1]"))))))
    (is
     (= {}
        @runs))))

(deftest a-client-follows-only-its-own-runs
  (let [runs
        (atom {})

        [_ started]
        (answer runs (request :post start-path "poller-secret" :body "{}"))

        run-path
        (str "/api/v1/acme/runs/" (:run-id started))]
    (swap! runs update (parse-uuid (:run-id started)) assoc :status :completed :result {:comments 2})
    (is
     (= [200 {:run-id (:run-id started) :status "completed" :team-id "devops" :workflow-id "review"
              :result {:comments 2}}]
        (answer runs (request :get run-path "poller-secret"))))
    (is
     (= 404
        (first (answer runs (request :get run-path "ci-secret")))))
    (is
     (= 401
        (first (answer runs (request :get run-path nil)))))
    (is
     (= 404
        (first (answer runs (request :get (str "/api/v1/acme/runs/" (random-uuid)) "poller-secret")))))))

(deftest a-finished-run-is-continued-in-its-session
  (let [runs
        (atom {})

        start
        (fn [path token body]
          (answer runs (request :post path token :body (util/to-json body))))

        [_ first-run]
        (start start-path "poller-secret" {:inputs {:pull_request 12}})

        continue
        (fn [& {:keys [path token run] :or {path start-path token "poller-secret" run (:run-id first-run)}}]
          (start path token {:inputs {:pull_request 12} :continues run}))]
    (testing "not while the earlier run works"
      (is
       (= 409
          (first (continue)))))
    (swap! runs update (parse-uuid (:run-id first-run)) assoc :status :completed :notified true)
    (let [[status second-run]
          (continue)

          recorded
          (get @runs (parse-uuid (:run-id second-run)))]
      (is
       (= 202
          status))
      (is
       (= {:type "api" :client "poller" :continues (:run-id first-run) :root (:run-id first-run)}
          (:trigger recorded)))
      (testing "the chain keeps its first run as root"
        (swap! runs update (parse-uuid (:run-id second-run)) assoc :status :completed :notified true)
        (let [[_ third-run]
              (continue :run (:run-id second-run))]
          (is
           (= [(:run-id second-run) (:run-id first-run)]
              ((juxt :continues :root) (:trigger (get @runs (parse-uuid (:run-id third-run))))))))))
    (testing "only the caller's own run of the same workflow, in a space"
      (is
       (= [404 404 422]
          [(first (continue :token "ci-secret"))
           (first (continue :run (str (random-uuid))))
           (first (continue :path "/api/v1/acme/teams/devops/workflows/other/runs"))])))))

(deftest a-failed-run-says-why
  (let [runs
        (atom {})

        [_ started]
        (answer runs (request :post start-path "poller-secret" :body "{}"))]
    (swap! runs update (parse-uuid (:run-id started)) assoc :status :failed :error "No result: rate limit")
    (is
     (= ["failed" "No result: rate limit"]
        ((juxt :status :error) (second (answer runs (request :get (str "/api/v1/acme/runs/" (:run-id started))
                                                             "poller-secret"))))))))
