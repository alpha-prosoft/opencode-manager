(ns manager-svc.opencode
  "The OpenCode server API of a session's sandbox. Every call authenticates
   with the session's Basic password. base-url is the server's URL, or
   {:url :directory} for the conversations of one directory of the server:
   a shared server keeps every run's conversation in the run's own folder."
  (:require [clojure.string :as string]
            [manager-svc.http :as http])
  (:import [java.nio.charset StandardCharsets]
           [java.util Base64]))

(def username "opencode")

(defn basic-auth
  [password]
  (str "Basic " (.encodeToString (Base64/getEncoder)
                                 (.getBytes (str username ":" password) StandardCharsets/UTF_8))))

(defn web-path
  ([directory]
   (web-path directory nil))
  ([directory conversation]
   (let [encoded
         (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                          (.getBytes ^String directory StandardCharsets/UTF_8))]
     (if conversation
       (str "/" encoded "/session/" conversation)
       (str "/" encoded)))))

(defn- url
  [base-url path]
  (let [{server :url directory :directory}
        (if (map? base-url) base-url {:url base-url})

        address
        (str (string/replace server #"/+$" "") path)]
    (if directory
      (str address (if (string/includes? path "?") "&" "?") (http/query-string {:directory directory}))
      address)))

(defn request!
  "The response of an OpenCode call; throws unless it is 2xx."
  [base-url password method path & {:keys [json timeout stream?]}]
  (http/checked!
   (http/request! (cond-> {:method method
                           :url (url base-url path)
                           :headers {"Authorization" (basic-auth password)
                                     "Accept" "application/json"}
                           :timeout-seconds (or timeout 30)
                           :stream? stream?}
                    json (assoc :json json)))
   (str "OpenCode " path)))

(defn- json-of
  [base-url password method path & options]
  (http/json-body (apply request! base-url password method path options)))

(defn text
  "The body of a GET as text, for callers that parse foreign JSON themselves."
  [base-url password path]
  (:body (request! base-url password :get path)))

(defn healthy?
  [base-url password]
  (try
    (true? (:healthy (json-of base-url password :get "/global/health" :timeout 2)))
    (catch Exception _
      false)))

(defn session-statuses
  "{conversation-id {:type \"idle\"|\"busy\"|\"retry\" ...}} with string ids."
  [base-url password]
  (into {}
        (map (fn [[k v]] [(name k) v]))
        (json-of base-url password :get "/session/status" :timeout 10)))

(defn busy-count
  "Conversations of the server (or of the access's directory) that are not
   idle; throws when unreachable."
  [base-url password]
  (count (remove #(= "idle" (:type %)) (vals (session-statuses base-url password)))))

(defn create-session!
  [base-url password title]
  (:id (json-of base-url password :post "/session" :json {:title title})))

(defn conversations
  "[{:id :title :directory ...}] of the server, or of the access's directory."
  [base-url password]
  (json-of base-url password :get "/session" :timeout 10))

(defn busy-anywhere?
  "True when a conversation in any directory of a shared server works:
   OpenCode tells the status only per directory. Asks the directories last
   used first; throws when unreachable."
  [base-url password]
  (boolean
   (some #(pos? (busy-count {:url base-url :directory %} password))
         (distinct (keep :directory (sort-by #(- (or (get-in % [:time :updated]) 0))
                                             (conversations base-url password)))))))

(defn messages
  [base-url password conversation]
  (json-of base-url password :get (str "/session/" conversation "/message")))

(defn prompt-async!
  "Prompts a conversation; agent names the agent of the server's
   configuration that answers, when it isn't the default one."
  ([base-url password conversation model text]
   (prompt-async! base-url password conversation model text nil))
  ([base-url password conversation model text agent]
   (let [[provider-id model-id]
         (string/split model #"/" 2)]
     (request! base-url password :post (str "/session/" conversation "/prompt_async")
               :json (cond-> {:model {:providerID provider-id :modelID model-id}
                              :parts [{:type "text" :text text}]}
                       agent (assoc :agent agent)))
     nil)))

(defn abort!
  [base-url password conversation]
  (request! base-url password :post (str "/session/" conversation "/abort"))
  nil)

(defn last-reply
  "Text of the last completed assistant message; throws when OpenCode reports an error."
  [base-url password conversation]
  (some (fn [{:keys [info parts]}]
          (cond
            (and (= "assistant" (:role info)) (:error info))
            (throw (ex-info (str "OpenCode reported an error: " (http/write-json (:error info)))
                            {:opencode-error true}))

            (and (= "assistant" (:role info)) (get-in info [:time :completed]))
            (string/trim (string/join "\n" (keep #(when (= "text" (:type %)) (:text %)) parts)))

            :else nil))
        (reverse (messages base-url password conversation))))

(defn events
  "The event stream response: {:status :body InputStream}. path is /event,
   or for a shared server /global/event, which carries the events of every
   directory, each as the :payload of its message."
  [base-url password path]
  (http/request! {:method :get
                  :url (url base-url path)
                  :headers {"Authorization" (basic-auth password)
                            "Accept" "text/event-stream"}
                  :timeout-seconds 30
                  :stream? true}))
