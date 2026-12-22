(ns manager-svc.sessions.routing-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [manager-svc.opencode :as opencode]
            [manager-svc.sessions.fixtures :as fixtures]
            [manager-svc.sessions.links :as links]
            [manager-svc.sessions.routing :as routing]
            [manager-svc.signing :as signing]
            [yaml.core :as yaml]))

(def session-id #uuid "11111111-1111-1111-1111-111111111111")

(defn- settings
  []
  (assoc (:settings (fixtures/system))
         :domain "example.test"
         :manager-service-url "http://manager:8000"
         :traefik-dynamic-file (str (fixtures/temp-dir) "/dynamic/sessions.yml")))

(deftest traefik-dynamic-file
  (let [system
        (fixtures/system)

        settings
        (settings)

        provider
        (routing/create settings (:sessions/backend system))]
    (routing/sync-routes! provider [{:id session-id}])
    (let [config
          (yaml/parse-string (slurp (:traefik-dynamic-file settings)) :keywords false)]
      (is
       (= {"rule" "Host(`example.test`)" "entryPoints" ["web"] "priority" 1000 "service" "manager"}
          (get-in config ["http" "routers" "manager"])))
      (is
       (= "HostRegexp(`^[a-z0-9-]+\\.example\\.test$`)"
          (get-in config ["http" "routers" "wake" "rule"])))
      (is
       (= {"rule" (str "Host(`" session-id ".example.test`)")
           "entryPoints" ["web"]
           "priority" 500
           "middlewares" ["opencode-forward-auth" "opencode-strip-cookie"]
           "service" (str "session-" session-id)}
          (get-in config ["http" "routers" (str "session-" session-id)])))
      (is
       (= [{"url" (str "http://opencode-" session-id ":4096")}]
          (get-in config ["http" "services" (str "session-" session-id) "loadBalancer" "servers"])))
      (is
       (= {"forwardAuth" {"address" "http://manager:8000/api/gateway/auth"
                          "authResponseHeaders" ["Authorization"]
                          "addAuthCookiesToResponse" ["oc_session"]}}
          (get-in config ["http" "middlewares" "opencode-forward-auth"])))
      (testing "the sandbox never receives the browser's cookies"
        (is
         (= {"headers" {"customRequestHeaders" {"Cookie" ""}}}
            (get-in config ["http" "middlewares" "opencode-strip-cookie"])))))
    (testing "removed sessions lose their routes"
      (routing/sync-routes! provider [])
      (is
       (= ["manager" "wake"]
          (sort (keys (get-in (yaml/parse-string (slurp (:traefik-dynamic-file settings)) :keywords false)
                              ["http" "routers"]))))))
    (testing "the file is rewritten when it disappears"
      (io/delete-file (:traefik-dynamic-file settings))
      (routing/sync-routes! provider [])
      (is
       (.exists (io/file (:traefik-dynamic-file settings)))))))

(deftest gateway-api-route
  (let [route
        (routing/http-route (assoc (settings) :gateway-namespace "traefik" :gateway-name "gw") {:id session-id})]
    (is
     (= {"name" (str "opencode-" session-id)
         "labels" {"opencode-manager/session" (str session-id)}}
        (get route "metadata")))
    (is
     (= {"parentRefs" [{"name" "gw" "namespace" "traefik"}]
         "hostnames" [(str session-id ".example.test")]}
        (select-keys (get route "spec") ["parentRefs" "hostnames"])))
    (is
     (= [{"name" (str "opencode-" session-id) "port" 4096}]
        (get-in route ["spec" "rules" 0 "backendRefs"])))
    (is
     (= {"type" "RequestHeaderModifier" "requestHeaderModifier" {"remove" ["Cookie"]}}
        (get-in route ["spec" "rules" 0 "filters" 1])))))

(deftest https-session-cookies-are-host-only
  (is
   (= ["__Host-oc_session"]
      (get (routing/forward-auth-config (assoc (settings) :public-scheme "https")) "addAuthCookiesToResponse"))))

(deftest session-hosts-and-keys
  (let [settings
        (settings)]
    (is
     (= session-id
        (links/session-id-from-host settings (str session-id ".Example.test:8000"))))
    (is
     (nil?
      (links/session-id-from-host settings "example.test")))
    (is
     (nil?
      (links/session-id-from-host settings "foo.example.test")))
    (is
     (= session-id
        (signing/derived-key-owner settings (links/secret-key settings session-id) #{links/password-purpose})))
    (is
     (nil?
      (signing/derived-key-owner settings (str session-id ".0000") #{links/password-purpose})))
    (is
     (= "/L3Nlc3Npb24vd29ya3NwYWNl"
        (links/open-path {:labels {}})))))

(deftest a-space-answers-on-a-host-people-can-read
  (let [settings
        (assoc (settings) :public-scheme "https" :public-port nil)

        team-space
        {:id (links/space-session-id "acme" "alpha" "reviews") :tenant "acme" :team-id "alpha"
         :labels {:space "reviews"}}

        tenant-space
        {:id (links/space-session-id "acme" nil "reviews") :tenant "acme" :team-id "alpha"
         :labels {:space "reviews" :space-teams "beta"}}]
    (is
     (= ["https://reviews--alpha--acme.example.test" "https://reviews--acme.example.test"]
        [(links/session-url settings team-space) (links/session-url settings tenant-space)]))
    (testing "the host says which session it is, and no other"
      (is
       (= [(:id team-space) (:id tenant-space)]
          [(links/session-id-from-host settings "reviews--alpha--acme.example.test")
           (links/session-id-from-host settings "Reviews--Acme.example.test:8443")]))
      (is
       (not= (:id team-space)
             (links/session-id-from-host settings "reviews--beta--acme.example.test")))
      (is
       (nil? (links/session-id-from-host settings "a--b--c--d.example.test"))))
    (testing "a session that is no space, or whose names don't fit a host label, keeps its id's host"
      (is
       (= (str "https://" session-id ".example.test")
          (links/session-url settings {:id session-id :tenant "acme" :team-id "alpha" :labels {}})))
      (is
       (nil? (links/space-host-label (assoc-in team-space [:labels :space] (apply str (repeat 60 "x"))))))
      (is
       (nil? (links/space-host-label (assoc team-space :team-id "a--b")))))
    (testing "the proxy routes both hosts to the session"
      (let [provider
            (routing/create settings (:sessions/backend (fixtures/system)))]
        (routing/sync-routes! provider [{:id (:id team-space) :alias "reviews--alpha--acme"}])
        (is
         (= (str "Host(`" (:id team-space) ".example.test`) || Host(`reviews--alpha--acme.example.test`)")
            (get-in (yaml/parse-string (slurp (:traefik-dynamic-file settings)) :keywords false)
                    ["http" "routers" (str "session-" (:id team-space)) "rule"]))))
      (is
       (= [(str (:id team-space) ".example.test") "reviews--alpha--acme.example.test"]
          (get-in (routing/http-route settings {:id (:id team-space) :alias "reviews--alpha--acme"})
                  ["spec" "hostnames"]))))))

(deftest a-link-into-a-space-names-the-run-and-its-conversation
  (let [run-id
        "22222222-2222-2222-2222-222222222222"]
    (is
     (= (str "/sessions/platform/" session-id "?conversation=ses_1&run=" run-id)
        (links/entry-path {:id session-id :sub "platform"} {:conversation "ses_1" :run run-id})))
    (is
     (= (opencode/web-path (str "/session/workspace/runs/" run-id) "ses_1")
        (links/open-path {} "ses_1" (links/run-directory run-id))))))
