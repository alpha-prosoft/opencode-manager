(ns manager-web.views-test
  (:require [clojure.test :refer [deftest is]]
            [manager-web.activities.views :as activities]
            [manager-web.admin.views :as admin]
            [manager-web.components.audit :as audit]
            [manager-web.components.live-activity :as live-activity]
            [manager-web.components.project-card :as project-card]
            [manager-web.format :as format]
            [manager-web.harnesses.views :as harnesses]
            [manager-web.team.views :as team]))

(deftest a-harness-says-where-each-credential-comes-from
  (is
   (= ["Jira: your account" "Jira: team account" "Jira: shared account" "Jira: shared account"
       "Jira: needs your credential"]
      (mapv #(harnesses/credential-text {:name "Jira" :source %}) ["user" :team :tenant "platform" nil]))))

(deftest harnesses-are-grouped-by-team-in-their-order
  (is
   (= [["ops" [{:team-id "ops" :id "a"} {:team-id "ops" :id "c"}]]
       ["demo" [{:team-id "demo" :id "b"}]]]
      (harnesses/by-team [{:team-id "ops" :id "a"} {:team-id "demo" :id "b"} {:team-id "ops" :id "c"}]))))

(deftest activity-fields-show-their-type-and-defaults
  (is
   (= ["minor | major" "Source" "string | integer" "boolean" "object"]
      (mapv activities/field-type [{:enum ["minor" "major"]}
                                   {:$ref "#/definitions/Source"}
                                   {:anyOf [{:type "string"} {:type "integer"} {:type "null"}]}
                                   {:type "boolean"}
                                   {}])))
  (is
   (= {:post true}
      (activities/defaults {:properties {:post {:default true} :branch {:type "string"}}}))))

(deftest admin-names-jobs-and-todays-runs
  (is
   (= ["Sync configuration" "Stop idle sessions" "Advance runs" "other"]
      (mapv admin/job-name [{:id "tenant-sync"} {:id :sessions-reaper} {:id "run-executor"} {:id "other"}])))
  (is
   (= ["—" "started just now"]
      [(admin/job-last-run {}) (admin/job-last-run {:running-since (.toISOString (js/Date.))})]))
  (is
   (= ["Git https://git.example.com/acme.git @ main"
       "Git https://git.example.com/team.git @ main · .platform"
       "Folder teams/devops/.platform of the tenant's source"
       "Written in the file that names it"
       "Directory on the server"]
      (mapv admin/source-label [{:type "git" :url "https://git.example.com/acme.git" :branch "main" :path "."}
                                {:type :git :url "https://git.example.com/team.git" :branch "main" :path ".platform"}
                                {:type "parent" :path "teams/devops/.platform"}
                                {:type "inline"}
                                {:type "path" :path "."}])))
  (is
   (= "2 completed, 1 failed"
      (admin/runs-today-hint (array-map :completed 2 :failed 1))))
  (is
   (= "none yet"
      (admin/runs-today-hint {}))))

(deftest audit-records-are-summarised
  (is
   (= ["Prompt, 12 tokens in, 0 out" "Agent reply" "bash: Run tests" "“Fix login”" "note"]
      (mapv audit/summary [{:type "message" :payload {:role "user" :tokens {:input 12}}}
                           {:type :message :payload {:role "assistant"}}
                           {:type "tool" :payload {:tool "bash" :state {:title "Run tests"}}}
                           {:type "conversation" :payload {:title "Fix login"}}
                           {:type "note"}]))))

(deftest the-monitor's-events-read-as-sentences
  (is
   (= [{:text "Blocked bash: rm is denied" :color :warning}
       {:text "edit: a.clj" :color :success}
       {:text "Edited src/a.clj" :color :default}
       {:text "Agent finished and is waiting" :color :default}]
      (mapv live-activity/describe [{:kind "tool.blocked" :tool "bash" :detail {:reason "rm is denied"}}
                                    {:kind :tool.end :tool "edit" :detail {:title "a.clj"}}
                                    {:kind "event" :detail {:event "file.edited" :details "{\"file\":\"src/a.clj\"}"}}
                                    {:kind "event" :detail {:event "session.idle"}}])))
  (is
   (= [3]
      (mapv :id (live-activity/shown-events [{:id 1 :kind "tool.start"}
                                             {:id 2 :kind "event" :detail {:event "session.status"}}
                                             {:id 3 :kind "tool.end"}])))))

(deftest a-project-card-names-its-repository-and-build
  (is
   (= "github acme/api"
      (project-card/repository-label {:scm {:provider :github :repository "acme/api"}})))
  (is
   (= ["CI api-build via jenkins" "CI first" nil]
      (mapv project-card/ci-label [{:ci {:job "api-build" :mcp-server "jenkins"}}
                                   {:ci {:jobs ["first" "second"]}}
                                   {}]))))

(deftest a-space-says-who-shares-it
  (let [me
        {:tenant-teams [{:id "devops" :name "DevOps"} {:id "payments" :name "Payments"}]}]
    (is
     (= ["This team only"
         "This team's server, shared with Payments"
         "Shared by DevOps: its server and its credentials"]
        [(team/space-sharing me "devops" {:level "team" :team "devops" :teams ["devops"]})
         (team/space-sharing me "devops" {:level "tenant" :team "devops" :teams ["devops" "payments"]})
         (team/space-sharing me "payments" {:level :tenant :team "devops" :teams ["devops" "payments"]})]))))

(deftest a-project-of-a-whole-workspace-has-no-branch
  (let [one
        {:branch "main" :scm {:provider :bitbucket :repository "acme/shop"}}

        workspace
        {:branch "main" :scm {:provider :bitbucket :repository "acme/*" :project "PLAT"}}]
    (is
     (= ["branch main" nil]
        [(project-card/branch-label one) (project-card/branch-label workspace)]))
    (is
     (= ["bitbucket acme/shop" "bitbucket acme/* project PLAT"]
        [(project-card/repository-label one) (project-card/repository-label workspace)]))))

(deftest a-team-configured-beside-its-tenant-says-so
  (is
   (= ["Git: https://git.example.com/t.git (main)" "A folder of the tenant's configuration"
       "Written in the tenant's configuration"]
      (mapv #(format/source-label {:repository %})
            [{:type :git :url "https://git.example.com/t.git" :branch "main"} {:type "parent"} {:type :inline}]))))
