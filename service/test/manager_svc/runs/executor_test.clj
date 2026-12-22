(ns manager-svc.runs.executor-test
  (:require [clojure.string :as string]
            [clojure.test :refer [deftest is testing]]
            [edd.test.fixture.dal :as mock]
            [manager-svc.signing :as signing]
            [manager-svc.runs.ci :as ci]
            [manager-svc.runs.executor :as executor]
            [manager-svc.runs.fixtures :as f]
            [manager-svc.runs.git :as git]
            [manager-svc.runs.handlers :as handlers]
            [manager-svc.runs.sandbox :as sandbox]
            [manager-svc.runs.tools :as tools]
            [manager-svc.sessions.api :as sessions]
            [manager-svc.http :as http]
            [manager-svc.opencode :as opencode])
  (:import [java.time Instant]))

(def run-id #uuid "11111111-1111-1111-1111-111111111111")

(def session-id (executor/session-id-for run-id))

(def diff
  "diff --git a/src/app.py b/src/app.py
--- a/src/app.py
+++ b/src/app.py
@@ -1,2 +1,3 @@
 import os
+import sys
 print(os.name)
")

(defn- fake-scm
  [calls]
  (fn [{:keys [provider]} {:keys [secret]}]
    {:git-username "x-access-token"
     :git-host "github.com"
     :token secret
     :open-pull-requests (fn [_] [])
     :pull-request (fn [repository number]
                     {:id number :title "Add sys" :author "dave" :source-branch "feature"
                      :source-commit "abc123" :destination-branch "main"
                      :url (str "https://github.com/" repository "/pull/" number)
                      :clone-url (str "https://github.com/" repository ".git")})
     :diff (fn [_ _] diff)
     :comment (fn [repository number content path line]
                (swap! calls conj [:comment (name provider) repository number path line (first (string/split-lines content))])
                (count @calls))
     :create-pull-request (fn [repository source destination title _description draft]
                            (swap! calls conj [:create-pr repository source destination title draft])
                            {:id 12 :url (str "https://github.com/" repository "/pull/12")
                             :source-branch source :destination-branch destination})}))

(defn- fake-opencode
  "Redefinitions of the OpenCode client; statuses is an atom of {conversation status}."
  [calls statuses]
  {#'opencode/create-session! (fn [_ password _title]
                                (let [conversation (str "conv-" (inc (count (filter #(= :create (first %)) @calls))))]
                                  (swap! calls conj [:create password conversation])
                                  conversation))
   #'opencode/prompt-async! (fn [_ _ conversation model text]
                              (swap! calls conj [:prompt conversation model text]))
   #'opencode/messages (fn [_ _ conversation]
                         (if (some #(= [:prompt conversation] (take 2 %)) @calls)
                           [{:info {:role "user"}}]
                           []))
   #'opencode/session-statuses (fn [_ _] @statuses)
   #'opencode/last-reply (fn [_ _ _] "done")
   #'opencode/abort! (fn [_ _ conversation] (swap! calls conj [:abort conversation]))})

(defn- with-fakes*
  [redefs f]
  (with-redefs-fn (merge {#'git/checkout! (fn [_] "abc123")
                          #'executor/idle-grace-seconds -1}
                         redefs)
    f))

(defn- run-state
  [system id]
  (:run ((get-in system [:test/edd :query]) {:query-id :get-run-source :run-id id})))

(defn- platform!
  [system cmd-id attrs]
  ((get-in system [:test/edd :command]) {:cmd-id cmd-id :id run-id :attrs attrs}))

(defn- start!
  [ctx workflow-id inputs]
  (f/command! ctx "alice" {:cmd-id :start-run
                           :id run-id
                           :attrs {:team-id "alpha" :workflow-id workflow-id :inputs inputs}}))

(defn- prompts
  [calls]
  (filter #(= :prompt (first %)) @calls))

(deftest a-review-run-from-start-to-posted-comments
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            statuses
            (atom {"conv-1" {:type "busy"}})

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})]
        (with-fakes* (fake-opencode calls statuses)
          (fn []
            (start! ctx "review-prs" {:pull-request 4})
            (executor/advance! system run-id)
            (testing "the run prepares the session and prompts the agent"
              (let [run (run-state system run-id)
                    session (get @store session-id)
                    config (http/read-json (get-in session [:sandbox :files "opencode/opencode.json"]))]
                (is
                 (= [:awaiting-result session-id "conv-1" "model-a"]
                    ((juxt :status :session-id :conversation :model) run)))
                (is
                 (= ["Review PRs · PR #4" :team "acme" "alpha" run-id "alice"]
                    ((juxt :name :visibility :tenant :team-id :run-id :sub) session)))
                (testing "the session carries the project of the run"
                  (is
                   (= ["app" "app"]
                      [(:project run) (:project session)])))
                (is
                 (= {:url "http://manager:8001/mcp/"
                     :headers {:X-Platform-Key (signing/derived-key (:settings system) "mcp" session-id)}}
                    (select-keys (get-in config [:mcp :platform]) [:url :headers])))
                (is
                 (= "http://manager:8001/llm/v1"
                    (get-in config [:provider :platform :options :baseURL])))
                (is
                 (= "conv-1"
                    (get-in session [:labels "conversation"])))
                (is
                 (= [true true "pw"]
                    [(:handed-over session) (:started session)
                     (get-in session [:sandbox :env "OPENCODE_SERVER_PASSWORD"])]))
                (is
                 (string/starts-with? (nth (first (prompts calls)) 3) "Review pull request #4 of acme/app."))
                (is
                 (= "platform/model-a"
                    (nth (first (prompts calls)) 2)))))
            (platform! system :submit-run-result
                       {:tool "submit_review"
                        :payload {:verdict "REQUEST_CHANGES"
                                  :summary "One problem"
                                  :findings [{:severity "major" :title "Unused import" :body "Remove it"
                                              :path "src/app.py" :line 2}
                                             {:severity "nit" :title "Elsewhere" :body "Off diff"
                                              :path "src/other.py" :line 40}]}})
            (reset! statuses {"conv-1" {:type "idle"}})
            (executor/advance! system run-id)
            (testing "the result is finalized, posted and the run completes"
              (let [run (run-state system run-id)]
                (is
                 (= :completed
                    (:status run)))
                (is
                 (= {:mode "auto" :comments 2 :inline 1 :folded 1}
                    (get-in run [:result :plan])))
                (is
                 (= 2
                    (get-in run [:result :posted])))
                (is
                 (= [[:comment "github" "acme/app" 4 nil nil "## Automated review: REQUEST CHANGES"]
                     [:comment "github" "acme/app" 4 "src/app.py" 2 "**major**: Unused import"]]
                    (filter #(= :comment (first %)) @calls)))
                (is
                 (= ["summary" "finding-0"]
                    (map :key (:posted-comments run))))
                (is
                 (true? (get-in @store [session-id :stopped])))
                (is
                 (true? (:notified run)))))))))))

(deftest the-agent-is-nudged-then-the-run-fails-without-a-result
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            {:keys [ctx system]}
            (f/env)]
        (with-fakes* (fake-opencode calls (atom {}))
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (executor/advance! system run-id)
            (let [run (run-state system run-id)]
              (is
               (= [:failed "No result: the agent finished without submitting a result"]
                  ((juxt :status :error) run)))
              (is
               (= 2
                  (:nudges run))))
            (is
             (= 2
                (count (filter #(string/includes? (nth % 3) "Call the `submit_document` tool now") (prompts calls)))))
            (is
             (true? (get-in @store [session-id :stopped])))))))))

(deftest an-unavailable-model-falls-back-to-the-next
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [calls
            (atom [])

            statuses
            (atom {"conv-1" {:type "retry" :attempt 3 :message "rate limited"}
                   "conv-2" {:type "busy"}})

            {:keys [ctx system]}
            (f/env)]
        (with-fakes* (fake-opencode calls statuses)
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (executor/advance! system run-id)
            (let [run (run-state system run-id)]
              (is
               (= [:awaiting-result "conv-2" "model-b" ["model-a: rate limited"]]
                  ((juxt :status :conversation :model :unavailable) run))))
            (is
             (some #{[:abort "conv-1"]} @calls))
            (swap! statuses assoc "conv-2" {:type "retry" :action {:reason "free_tier_limit"} :message "free tier"})
            (executor/advance! system run-id)
            (is
             (= [:failed "No result: model-a: rate limited; model-b: free tier"]
                ((juxt :status :error) (run-state system run-id))))))))))

(deftest an-implementation-opens-a-pull-request-and-follows-its-failed-build
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [calls
            (atom [])

            tool-calls
            (atom [])

            statuses
            (atom {"conv-1" {:type "busy"}})

            ci-tool
            (fn [_ _ _ tool arguments]
              (swap! tool-calls conj [tool arguments])
              (case tool
                "get_build" {:number 5 :result "FAILURE" :building false :url "http://jenkins/5"
                             :started (+ 5000 (.toEpochMilli (Instant/now)))
                             :stages [{:name "build" :status "SUCCESS"} {:name "test" :status "FAILED"}]}
                "get_build_log" "AssertionError: expected 1"))

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls) :runs/ci ci-tool})]
        (with-fakes* (merge (fake-opencode calls statuses)
                            {#'git/diff (fn [_] diff)
                             #'git/commit-and-push! (fn [{:keys [ref message author]}]
                                                      (swap! calls conj [:push ref (first (string/split-lines message)) author])
                                                      "c0ffee1234567890")
                             #'ci/poll-seconds -1})
          (fn []
            (start! ctx "implement" {:task "Add a health endpoint"})
            (executor/advance! system run-id)
            (platform! system :submit-run-result {:tool "submit_implementation"
                                                  :payload {:title "Add health endpoint" :summary "Adds /health"
                                                            :verified true}})
            (reset! statuses {})
            (executor/advance! system run-id)
            (let [run (run-state system run-id)
                  follow-up-id (get-in run [:result :ci :follow-up-run])
                  follow-up (run-state system follow-up-id)]
              (is
               (= :completed
                  (:status run)))
              (is
               (= [[:push (str "refs/heads/agent/" run-id) "Add health endpoint"
                    ["alice (via Agent Platform)" "alice@users.local"]]]
                  (filter #(= :push (first %)) @calls)))
              (is
               (= [[:create-pr "acme/app" (str "agent/" run-id) "main" "Add health endpoint" false]]
                  (filter #(= :create-pr (first %)) @calls)))
              (is
               (= ["src/app.py"]
                  (get-in run [:result :files])))
              (is
               (= {:pull-request {:id 12 :url "https://github.com/acme/app/pull/12" :draft false}
                   :build {:state "failed" :number 5 :follow-up-run follow-up-id}}
                  (select-keys (manager-svc.runs.model/outcome (:result run)) [:pull-request :build])))
              (is
               (= :github
                  (manager-svc.runs.model/scm-provider run))
               "the run knows where it delivered its pull request")
              (is
               (= ["get_build" {:job "app/PR-12" :number "lastBuild"}]
                  (first @tool-calls)))
              (is
               (= ["analysis" "alice" {:type "ci_failure" :run run-id :build 5 :by "alice"}]
                  ((juxt :activity :created-by :trigger) follow-up)))
              (is
               (string/includes? (get-in follow-up [:inputs :brief]) "Failed stage(s): test."))
              (is
               (string/includes? (get-in follow-up [:inputs :brief]) "AssertionError: expected 1")))))))))

(deftest interactive-workspaces-complete-once-the-agent-is-prompted
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            {:keys [ctx system]}
            (f/env)]
        (with-fakes* (fake-opencode calls (atom {}))
          (fn []
            (start! ctx "workspace" {:title "Poke around" :prompt "List the files"})
            (executor/advance! system run-id)
            (let [run (run-state system run-id)]
              (is
               (= [:completed {:session-id session-id}]
                  ((juxt :status :result) run))))
            (is
             (= [:private "Poke around"]
                ((juxt :visibility :name) (get @store session-id))))
            (is
             (nil? (get-in @store [session-id :stopped])))
            (is
             (= "List the files"
                (nth (first (prompts calls)) 3)))))))))

(deftest failing-steps-are-retried-then-fail-the-run
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [{:keys [ctx system]}
            (f/env)]
        (with-fakes* {#'manager-svc.sessions.api/create-session! (fn [_ _] (throw (RuntimeException. "docker is down")))}
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (executor/advance! system run-id)
            (is
             (= [:preparing 1 "docker is down"]
                (let [run (run-state system run-id)]
                  [(:status run) (:attempts run) (get-in run [:last-step-error :message])])))
            (executor/advance! system run-id)
            (executor/advance! system run-id)
            (is
             (= [:failed "docker is down"]
                ((juxt :status :error) (run-state system run-id))))))))))

(deftest permanent-errors-fail-the-run-at-once
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [{:keys [ctx system]}
            (f/env {:runs/scm (fn [_ _] (throw (ex-info "Unknown SCM provider" {:permanent true})))})]
        (with-fakes* {}
          (fn []
            (start! ctx "review-prs" {:pull-request 4})
            (executor/advance! system run-id)
            (is
             (= [:failed "Unknown SCM provider"]
                ((juxt :status :error) (run-state system run-id))))))))))

(deftest preparing-again-reuses-the-session
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [{:keys [ctx system]}
            (f/env)

            checkouts
            (atom 0)]
        (swap! store assoc session-id {:id session-id :secret-key "pw" :ready false})
        (with-fakes* {#'git/checkout! (fn [_] (swap! checkouts inc) "abc")}
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (platform! system :mark-run-preparing nil)
            (executor/advance! system run-id)
            (is
             (= [:running session-id]
                ((juxt :status :session-id) (run-state system run-id))))
            (is
             (= 0
                @checkouts))))))))

(deftest cancelled-runs-release-their-session
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [{:keys [ctx system]}
            (f/env)]
        (with-fakes* (fake-opencode (atom []) (atom {"conv-1" {:type "busy"}}))
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (executor/advance! system run-id)
            (f/command! ctx "alice" {:cmd-id :cancel-run :id run-id})
            (executor/advance! system run-id)
            (let [run (run-state system run-id)]
              (is
               (= [:cancelled true]
                  ((juxt :status :session-released) run))))
            (is
             (true? (get-in @store [session-id :stopped])))))))))

(deftest a-session-that-failed-to-start-fails-the-run-at-once
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [{:keys [ctx system]}
            (f/env)]
        (with-fakes* (fake-opencode (atom []) (atom {}))
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (with-redefs [sessions/ready? (constantly false)]
              (executor/advance! system run-id))
            (swap! store update session-id assoc :ready false :error "image not found")
            (executor/advance! system run-id)
            (is
             (= [:failed "The session could not start: image not found"]
                ((juxt :status :error) (run-state system run-id))))))))))

(deftest a-session-that-stopped-before-it-was-ready-is-started-again
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [{:keys [ctx system]}
            (f/env)]
        (with-fakes* (fake-opencode (atom []) (atom {}))
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (with-redefs [sessions/ready? (constantly false)]
              (executor/advance! system run-id))
            (swap! store update session-id assoc :ready false :started false :stopped-at "2026-01-01T00:00:00Z")
            (executor/advance! system run-id)
            (is
             (= [:running true]
                [(:status (run-state system run-id)) (get-in @store [session-id :started])]))))))))

(deftest a-repeated-pass-reuses-the-labelled-conversation
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            {:keys [ctx system]}
            (f/env)]
        (with-fakes* (fake-opencode calls (atom {"conv-9" {:type "busy"}}))
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (with-redefs [executor/start-conversation! (fn [& _] :wait)]
              (executor/advance! system run-id))
            (swap! store update-in [session-id :labels] assoc :run-conversation "0:conv-9")
            (swap! calls conj [:prompt "conv-9" "platform/model-a" "earlier pass"])
            (executor/advance! system run-id)
            (is
             (= [:awaiting-result "conv-9"]
                ((juxt :status :conversation) (run-state system run-id))))
            (is
             (= 1
                (count (prompts calls))))
            (is
             (empty? (filter #(= :create (first %)) @calls)))))))))

(deftest a-conversation-of-an-earlier-model-is-not-reused
  (is
   (nil? (executor/reusable-conversation {:labels {:run-conversation "0:conv-1"}} {:model-index 1})))
  (is
   (= "conv-1"
      (executor/reusable-conversation {:labels {:run-conversation "0:conv-1"}} {}))))

(deftest a-run-cancelled-while-preparing-releases-its-session
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [{:keys [ctx system]}
            (f/env)]
        (with-fakes* {#'handlers/prepare! (fn [_] (f/command! ctx "alice" {:cmd-id :cancel-run :id run-id}))}
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (executor/advance! system run-id)
            (is
             (= [:cancelled nil true]
                ((juxt :status :session-id :session-released) (run-state system run-id))))
            (is
             (true? (get-in @store [session-id :stopped])))))))))

(deftest a-successful-pass-clears-earlier-step-errors
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [{:keys [ctx system]}
            (f/env)]
        (with-fakes* {#'sessions/ready? (constantly false)}
          (fn []
            (start! ctx "analyse" {:brief "Look at the architecture"})
            (executor/advance! system run-id)
            (with-redefs [sessions/ready? (fn [& _] (throw (RuntimeException. "opencode unreachable")))]
              (executor/advance! system run-id))
            (is
             (= [:running 1]
                ((juxt :status :attempts) (run-state system run-id))))
            (executor/advance! system run-id)
            (is
             (= [:running 0]
                ((juxt :status :attempts) (run-state system run-id))))))))))

(deftest ci-polls-update-the-run-only-when-the-build-changes
  (is
   (= :check-run-ci
      (executor/ci-command {:state "running" :build {:number 3}} {:state "running" :build {:number 3 :duration 5}})))
  (is
   (= :update-run-ci
      (executor/ci-command {:state "running" :build {:number 3}} {:state "passed" :build {:number 3}})))
  (is
   (= :update-run-ci
      (executor/ci-command {:state "waiting"} {:state "running" :build {:number 1}}))))

(deftest runs-advance-on-the-bounded-pool
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [submitted
            (atom [])

            pool
            (proxy [java.util.concurrent.AbstractExecutorService] []
              (execute [task] (swap! submitted conj task))
              (shutdown [])
              (shutdownNow [] [])
              (isShutdown [] false)
              (isTerminated [] false)
              (awaitTermination [_ _] true))

            {:keys [ctx system]}
            (f/env {:runs/executor pool})]
        (start! ctx "analyse" {:brief "Look at the architecture"})
        (executor/execute! system)
        (executor/execute! system)
        (is
         (= 1
            (count @submitted)))
        (with-redefs [executor/advance! (fn [_ _] nil)]
          ((first @submitted)))
        (executor/execute! system)
        (is
         (= 2
            (count @submitted)))))))

(deftest sessions-are-shared-as-the-workflow-and-the-team-admin-say
  (let [interactive
        {:interactive true}

        automated
        {:interactive false}]
    (is
     (= {:person-team :private :person-tenant :tenant :automated-team :team :automated-tenant :tenant
         :team-session :team :team-session-for-the-tenant :tenant}
        {:person-team (executor/visibility {:visibility "team"} interactive {:created-by "alice"})
         :person-tenant (executor/visibility {:visibility "tenant"} interactive {:created-by "alice"})
         :automated-team (executor/visibility {:visibility "team"} automated {:platform-started true})
         :automated-tenant (executor/visibility {:visibility "tenant"} automated {:platform-started true})
         :team-session (executor/visibility {:visibility "team"} interactive
                                            {:platform-started true :session-visibility :team})
         :team-session-for-the-tenant (executor/visibility {:visibility "team"} interactive
                                                           {:platform-started true :session-visibility "tenant"})}))
    (testing "a person's choice for their run wins over the workflow"
      (is
       (= {:private-on-a-team-workflow :private :tenant-on-a-team-workflow :tenant :team-on-a-tenant-workflow :team}
          {:private-on-a-team-workflow (executor/visibility {:visibility "team"} automated
                                                            {:created-by "alice" :session-visibility :private})
           :tenant-on-a-team-workflow (executor/visibility {:visibility "team"} interactive
                                                           {:created-by "alice" :session-visibility :tenant})
           :team-on-a-tenant-workflow (executor/visibility {:visibility "tenant"} interactive
                                                           {:created-by "alice" :session-visibility "team"})})))))

(deftest sessions-are-named-after-what-they-work-on
  (is
   (= ["Review · PR #4" "Review · Change 7" "Fix login" "Review"]
      [(executor/session-title {:name "Review"} {:inputs {:pull-request 4} :trigger {:scm {:provider "github"}}})
       (executor/session-title {:name "Review"} {:inputs {:pull-request 7} :trigger {:scm {:provider "gerrit"}}})
       (executor/session-title {:name "Review"} {:inputs {:title "Fix login"}})
       (executor/session-title {:name "Review"} {:inputs {}})])))

(def other-run-id #uuid "22222222-2222-2222-2222-222222222222")

(defn- space-opencode
  "The OpenCode client of a shared server: conversations are kept per
   directory, as the server keeps them."
  [calls conversations]
  {#'opencode/conversations (fn [{:keys [directory]} _]
                              (vec (get @conversations directory)))
   #'opencode/create-session! (fn [{:keys [directory]} _ title]
                                (let [conversation (str "conv-" (inc (count (mapcat val @conversations))))]
                                  (swap! conversations update directory (fnil conj []) {:id conversation :title title})
                                  (swap! calls conj [:create directory title])
                                  conversation))
   #'opencode/prompt-async! (fn [{:keys [directory]} _ conversation model text agent]
                              (swap! calls conj [:prompt directory conversation model agent text]))
   #'opencode/messages (fn [_ _ conversation]
                         (vec (for [[kind _ prompted _ _ text] @calls
                                    :when (and (= :prompt kind) (= conversation prompted))]
                                {:info {:role "user"} :parts [{:type "text" :text text}]})))
   #'opencode/session-statuses (fn [_ _]
                                 (if (some #{[:agent-stopped]} @calls)
                                   {}
                                   (into {} (for [{:keys [id]} (mapcat val @conversations)] [id {:type "busy"}]))))
   #'executor/submission-grace-seconds -1
   #'opencode/last-reply (fn [_ _ _] "done")
   #'opencode/abort! (fn [{:keys [directory]} _ conversation] (swap! calls conj [:abort directory conversation]))})

(deftest runs-of-a-space-share-one-session-each-in-its-own-folder
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            conversations
            (atom {})

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})

            space-session
            (executor/space-session-id "acme" "alpha" "reviews")

            start!
            (fn [id pull-request]
              (f/command! ctx "alice" {:cmd-id :start-run :id id
                                       :attrs {:team-id "alpha" :workflow-id "review-shared"
                                               :inputs {:pull-request pull-request}}}))

            directory
            #(str "/session/workspace/runs/" %)]
        (with-fakes* (space-opencode calls conversations)
          (fn []
            (start! run-id 4)
            (start! other-run-id 5)
            (executor/advance! system run-id)
            (executor/advance! system other-run-id)
            (let [session (get @store space-session)
                  config (http/read-json (get-in session [:sandbox :files "opencode/opencode.json"]))
                  [first-run second-run] (map #(run-state system %) [run-id other-run-id])]
              (testing "both runs work in the space's one session, which the platform owns"
                (is
                 (= [space-session space-session]
                    (map :session-id [first-run second-run])))
                (is
                 (= 1
                    (count @store)))
                (is
                 (= ["Code review" :team "platform" "reviews" nil]
                    ((juxt :name :visibility :sub (comp :space :labels) :run-id) session))))
              (testing "its configuration holds the agents of the space's workflows and the result tools"
                (is
                 (= ["reviewer"]
                    (map name (keys (:agent config)))))
                (is
                 (some? (get-in config [:mcp :platform]))))
              (testing "each run has its own conversation in its own folder, answered by its workflow's agent"
                (is
                 (= [[(directory run-id) "Review together · PR #4"]
                     [(directory other-run-id) "Review together · PR #5"]]
                    (map (comp vec rest) (filter #(= :create (first %)) @calls))))
                (is
                 (= [[(directory run-id) "reviewer"] [(directory other-run-id) "reviewer"]]
                    (map (juxt second #(nth % 4)) (filter #(= :prompt (first %)) @calls))))
                (is
                 (string/includes? (last (first (filter #(= :prompt (first %)) @calls)))
                                   (str "pass \"run\": \"" run-id "\"")))
                (is
                 (.isDirectory (java.io.File. (str "target/test-data/workspaces/" space-session "/runs/" run-id)))))
              (testing "a repeated pass finds the conversation again by its title"
                (is
                 (= "conv-1"
                    (#'executor/conversation! system first-run
                                              {:name "Review together"}
                                              {:url "x" :directory (directory run-id)} "pw")))))
            (testing "a finished run leaves the shared session running"
              (platform! system :submit-run-result
                         {:tool "submit_review" :payload {:verdict "APPROVE" :summary "Fine" :findings []}})
              (executor/advance! system run-id)
              (is
               (= [:completed nil]
                  [(:status (run-state system run-id)) (get-in @store [space-session :stopped])])))))))))

(deftest a-result-on-a-shared-server-names-its-run
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})

            space-session
            (executor/space-session-id "acme" "alpha" "reviews")

            review
            {:verdict "APPROVE" :summary "Fine" :findings []}

            submit
            (fn [arguments]
              (try
                (tools/submit! system (get @store space-session) "submit_review" arguments)
                (catch clojure.lang.ExceptionInfo e
                  (ex-message e))))]
        (with-fakes* (space-opencode calls (atom {}))
          (fn []
            (f/command! ctx "alice" {:cmd-id :start-run :id run-id
                                     :attrs {:team-id "alpha" :workflow-id "review-shared" :inputs {:pull-request 4}}})
            (executor/advance! system run-id)
            (is
             (string/includes? (submit review) "Pass \"run\""))
            (is
             (= "This session does not belong to a platform run"
                (submit (assoc review :run (str (random-uuid))))))
            (is
             (not (string/includes? (str (submit (assoc review :run (str run-id)))) "run")))
            (is
             (some? (:submission (run-state system run-id))))
            (testing "the tools a shared server lists ask for the run"
              (is
               (= [true true]
                  [(contains? (get-in (tools/naming-the-run (first tools/tools)) [:inputSchema :properties]) :run)
                   (some? (some #{"run"} (get-in (tools/naming-the-run (first tools/tools)) [:inputSchema :required])))])))))))))

(deftest a-space-of-the-tenant-has-one-session-and-names-agents-by-team
  (let [shared
        {:id "reviews" :level :tenant :team "alpha"}

        own
        {:id "reviews" :level :team :team "alpha"}]
    (is
     (= (executor/space-session-id "acme" "alpha" "reviews")
        (executor/space-session-id "acme" own)))
    (is
     (not= (executor/space-session-id "acme" own)
           (executor/space-session-id "acme" shared)))
    (is
     (= ["beta-reviewer" "reviewer"]
        [(executor/space-agent-id shared "beta" {:id "review" :agent "reviewer"})
         (executor/space-agent-id own "alpha" {:id "review" :agent "reviewer"})]))
    (testing "a workflow with instructions of its own gets an agent of its own"
      (is
       (= ["beta-engineer-support" "engineer-migration"]
          [(executor/space-agent-id shared "beta" {:id "support" :agent "engineer" :options {:instructions-file "a.md"}})
           (executor/space-agent-id own "alpha" {:id "migration" :agent "engineer" :options {:instructions-file "b.md"}})])))))

(deftest a-stopped-space-picks-up-a-changed-configuration
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})

            space-session
            (executor/space-session-id "acme" "alpha" "reviews")

            start!
            (fn [id]
              (f/command! ctx "alice" {:cmd-id :start-run :id id
                                       :attrs {:team-id "alpha" :workflow-id "review-shared"
                                               :inputs {:pull-request 4}}})
              (executor/advance! system id))

            changed
            (fn [system opts]
              (assoc (sandbox/sandbox (:settings system) (assoc opts :interactive true :result-tool true :password "pw"))
                     :image "another-image"))

            image
            #(get-in @store [space-session :sandbox :image])

            version
            #(get-in @store [space-session :labels :space-version])]
        (with-fakes* (space-opencode calls (atom {}))
          (fn []
            (start! run-id)
            (let [built (version)]
              (testing "while it runs it keeps what it started with"
                (with-redefs [sandbox/space-sandbox changed]
                  (start! other-run-id))
                (is
                 (= [true built]
                    [(not= "another-image" (image)) (version)])))
              (testing "stopped, the next run gives it the new sandbox"
                (swap! store assoc-in [space-session :stopped] true)
                (with-redefs [sandbox/space-sandbox changed]
                  (start! #uuid "33333333-3333-3333-3333-333333333333"))
                (is
                 (= "another-image"
                    (image)))
                (is
                 (not= built
                       (version)))))))))))

(deftest a-teams-spaces-are-listed-with-their-session
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})

            spaces
            #(f/query ctx % {:query-id :list-spaces :team-id "alpha"})]
        (with-fakes* (space-opencode calls (atom {}))
          (fn []
            (testing "before any run the space has no session"
              (is
               (= [{:id "reviews" :name "Code review" :level :team :team "alpha" :harness "default"
                    :teams ["alpha"] :session nil}]
                  (mapv #(select-keys % [:id :name :level :team :harness :teams :session])
                        (spaces "alice"))))
              (is
               (= #{{:team-id "alpha" :id "review-shared" :name "Review together"}
                    {:team-id "alpha" :id "review-any" :name "Review any repository"}}
                  (set (:workflows (first (spaces "alice")))))))
            (f/command! ctx "alice" {:cmd-id :start-run :id run-id
                                     :attrs {:team-id "alpha" :workflow-id "review-shared" :inputs {:pull-request 4}}})
            (executor/advance! system run-id)
            (is
             (= (executor/space-session-id "acme" "alpha" "reviews")
                (get-in (first (spaces "alice")) [:session :id])))
            (testing "only the team's members list them"
              (is
               (thrown? clojure.lang.ExceptionInfo
                        (spaces "mallory"))))))))))

(deftest two-runs-reaching-a-new-space-together-create-it-once
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            created
            (atom 0)

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})

            create!
            sessions/create-session!

            start!
            (fn [id]
              (f/command! ctx "alice" {:cmd-id :start-run :id id
                                       :attrs {:team-id "alpha" :workflow-id "review-shared"
                                               :inputs {:pull-request 4}}}))]
        (with-fakes* (merge (space-opencode calls (atom {}))
                            {#'sessions/create-session! (fn [system opts]
                                                          (swap! created inc)
                                                          (Thread/sleep 200)
                                                          (create! system opts))})
          (fn []
            (start! run-id)
            (start! other-run-id)
            (let [passes
                  (mapv #(future (#'executor/prepare! system (run-state system %))) [run-id other-run-id])]
              (run! deref passes))
            (is
             (= 1
                @created))
            (is
             (= 1
                (count @store)))))))))

(deftest a-run-names-its-repository-where-the-workflow-covers-a-workspace
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [calls
            (atom [])

            {:keys [ctx system]}
            (f/env {:runs/scm (fn [source credential]
                                (assoc ((fake-scm calls) source credential)
                                       :project-of (fn [repository] (if (= "acme/app" repository) "PLAT" "OTHER"))))})

            start
            (fn [id inputs]
              (try
                (f/command! ctx "alice" {:cmd-id :start-run :id id
                                         :attrs {:team-id "alpha" :workflow-id "review-any" :inputs inputs}})
                :started
                (catch clojure.lang.ExceptionInfo e
                  (ex-message e))))]
        (with-fakes* (space-opencode calls (atom {}))
          (fn []
            (testing "the run says which repository, and only one of the workspace"
              (is
               (string/includes? (start (random-uuid) {:pull-request 4}) "name the repository of acme/*"))
              (is
               (string/includes? (start (random-uuid) {:pull-request 4 :repository "globex/app"})
                                 "globex/app is not a repository of acme/*"))
              (is
               (= :started
                  (start run-id {:pull-request 4 :repository "acme/app"}))))
            (executor/advance! system run-id)
            (let [run (run-state system run-id)]
              (is
               (= ["acme/app" :awaiting-result]
                  [(get-in run [:trigger :scm :repository]) (:status run)]))
              (is
               (string/includes? (last (first (filter #(= :prompt (first %)) @calls)))
                                 "Review pull request #4 of acme/app.")))
            (testing "a repository of another project of the provider fails the run with the reason"
              (start other-run-id {:pull-request 5 :repository "acme/elsewhere"})
              (dotimes [_ 6]
                (executor/advance! system other-run-id))
              (let [run (run-state system other-run-id)]
                (is
                 (= :failed
                    (:status run)))
                (is
                 (string/includes? (pr-str (select-keys run [:error :message :step-errors]))
                                   "acme/elsewhere belongs to project OTHER, not PLAT"))))))))))

(deftest a-run-continues-the-session-of-the-run-before-it
  (mock/with-mock-dal
    (f/with-fakes [_]
      (let [calls
            (atom [])

            conversations
            (atom {})

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})

            command!
            (get-in system [:test/edd :command])

            continuation
            #uuid "33333333-3333-3333-3333-333333333333"

            prompts
            #(filter (fn [call] (= :prompt (first call))) @calls)]
        (with-fakes* (space-opencode calls conversations)
          (fn []
            (f/command! ctx "alice" {:cmd-id :start-run :id run-id
                                     :attrs {:team-id "alpha" :workflow-id "review-shared" :inputs {:pull-request 4}}})
            (executor/advance! system run-id)
            (command! {:cmd-id :submit-run-result :id run-id
                       :attrs {:tool "submit_review" :payload {:verdict "REQUEST_CHANGES" :summary "One" :findings []}}})
            (executor/advance! system run-id)
            (command! {:cmd-id :start-run :id continuation
                       :attrs {:tenant "acme" :team-id "alpha" :workflow-id "review-shared"
                               :inputs {:pull-request 4}
                               :trigger {:type "api" :client "poller" :continues (str run-id) :root (str run-id)}
                               :created-by "platform:api"}})
            (executor/advance! system continuation)
            (let [first-run (run-state system run-id)
                  second-run (run-state system continuation)]
              (testing "the same conversation in the same folder, no new one"
                (is
                 (= [(:conversation first-run) :awaiting-result]
                    [(:conversation second-run) (:status second-run)]))
                (is
                 (= 1
                    (count (filter #(= :create (first %)) @calls))))
                (is
                 (= [(str "/session/workspace/runs/" run-id) (str "/session/workspace/runs/" run-id)]
                    (map second (prompts)))))
              (testing "the agent is asked to go on from its earlier findings, and told the new run"
                (is
                 (string/includes? (last (last (prompts))) "has new commits. Continue your review"))
                (is
                 (string/includes? (last (last (prompts))) (str "\"run\": \"" continuation "\""))))
              (testing "a repeated pass does not prompt again"
                (#'executor/start-conversation! system (assoc second-run :status :running) (java.time.Instant/now))
                (is
                 (= 2
                    (count (prompts))))))))))))

(defn- in-space
  "Calls f with the pieces a test of runs in the space `reviews` needs."
  [f]
  (mock/with-mock-dal
    (f/with-fakes [store]
      (let [calls
            (atom [])

            conversations
            (atom {})

            {:keys [ctx system]}
            (f/env {:runs/scm (fake-scm calls)})]
        (with-fakes* (space-opencode calls conversations)
          (fn []
            (f {:store store :calls calls :conversations conversations :ctx ctx :system system
                :space (executor/space-session-id "acme" "alpha" "reviews")
                :start! (fn [id trigger]
                          ((get-in system [:test/edd :command])
                           {:cmd-id :start-run :id id
                            :attrs {:tenant "acme" :team-id "alpha" :workflow-id "review-shared"
                                    :inputs {:pull-request 4}
                                    :trigger (merge {:type "api" :client "poller"} trigger)
                                    :created-by "platform:api"}}))
                :submit! (fn [id]
                           ((get-in system [:test/edd :command])
                            {:cmd-id :submit-run-result :id id
                             :attrs {:tool "submit_review"
                                     :payload {:verdict "APPROVE" :summary "Fine" :findings []}}}))})))))))

(deftest a-space-that-is-down-is-started-by-the-next-run
  (in-space
   (fn [{:keys [store system space start!]}]
     (start! run-id nil)
     (executor/advance! system run-id)
     (swap! store assoc-in [space :error] "Could not pull image")
     (start! other-run-id nil)
     (executor/advance! system other-run-id)
     (is
      (= [nil :awaiting-result]
         [(get-in @store [space :error]) (:status (run-state system other-run-id))])))))

(deftest a-space-that-moved-to-another-team-says-what-to-do
  (in-space
   (fn [{:keys [store system space start!]}]
     (start! run-id nil)
     (executor/advance! system run-id)
     (swap! store assoc-in [space :team-id] "beta")
     (start! other-run-id nil)
     (executor/advance! system other-run-id)
     (is
      (string/includes? (:error (run-state system other-run-id)) "delete its session")))))

(deftest a-cancelled-run-stops-its-agent-but-not-the-space
  (in-space
   (fn [{:keys [store calls ctx system space start!]}]
     (start! run-id nil)
     (executor/advance! system run-id)
     (f/command! ctx "carol" {:cmd-id :cancel-run :id run-id})
     (executor/advance! system run-id)
     (is
      (= [[[:abort (str "/session/workspace/runs/" run-id) "conv-1"]] nil]
         [(filter #(= :abort (first %)) @calls) (get-in @store [space :stopped])])))))

(deftest a-nudge-goes-to-the-workflows-own-agent-and-names-the-run
  (in-space
   (fn [{:keys [calls system start!]}]
     (start! run-id nil)
     (executor/advance! system run-id)
     (swap! calls conj [:agent-stopped])
     (executor/advance! system run-id)
     (let [[_ _ conversation _ agent text]
           (second (filter #(= :prompt (first %)) @calls))]
       (is
        (= ["conv-1" "reviewer"]
           [conversation agent]))
       (is
        (string/includes? text "You have not submitted your result yet"))
       (is
        (string/includes? text (str "\"run\": \"" run-id "\"")))))))

(deftest runs-of-one-chain-take-turns
  (in-space
   (fn [{:keys [calls system start! submit!]}]
     (let [third
           #uuid "33333333-3333-3333-3333-333333333333"

           chain
           {:continues (str run-id) :root (str run-id)}

           status
           #(:status (run-state system %))]
       (start! run-id nil)
       (executor/advance! system run-id)
       (submit! run-id)
       (executor/advance! system run-id)
       (start! other-run-id chain)
       (Thread/sleep 5)
       (start! third chain)
       (executor/advance! system third)
       (executor/advance! system other-run-id)
       (executor/advance! system third)
       (is
        (= [:awaiting-result :preparing]
           [(status other-run-id) (status third)]))
       (submit! other-run-id)
       (executor/advance! system other-run-id)
       (executor/advance! system third)
       (is
        (= [:completed :awaiting-result]
           [(status other-run-id) (status third)]))
       (is
        (= 1
           (count (filter #(= :create (first %)) @calls))))))))

(deftest a-chain-whose-space-was-made-anew-starts-a-new-conversation
  (in-space
   (fn [{:keys [conversations system start! submit!]}]
     (start! run-id nil)
     (executor/advance! system run-id)
     (submit! run-id)
     (executor/advance! system run-id)
     (reset! conversations {"elsewhere" [{:id "conv-9" :title "other"}]})
     (start! other-run-id {:continues (str run-id) :root (str run-id)})
     (executor/advance! system other-run-id)
     (is
      (= [:awaiting-result "conv-2"]
         ((juxt :status :conversation) (run-state system other-run-id)))))))

(deftest a-run-in-a-space-cannot-be-private
  (in-space
   (fn [{:keys [ctx]}]
     (is
      (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be private"
                        (f/command! ctx "alice" {:cmd-id :start-run :id run-id
                                                 :attrs {:team-id "alpha" :workflow-id "review-shared"
                                                         :inputs {:pull-request 4} :visibility "private"}}))))))
