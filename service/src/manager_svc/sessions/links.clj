(ns manager-svc.sessions.links
  "Hosts, URLs and keys of a session. A session lives on its own subdomain
   <id>.<domain>. Its OpenCode server password and the keys its sandbox
   presents to the platform's gateways are derived from the id
   (manager-svc.signing/derived-key), one per purpose.

   The session of a space also answers on a host people can read and keep:
   <space>--<team>--<tenant>.<domain>, or <space>--<tenant>.<domain> for a
   space of the tenant. Nothing is looked up for it: a space's session id
   is derived from those names (space-session-id), so the host says which
   session it is, and the session is checked like any other."
  (:require [clojure.string :as string]
            [manager-svc.config :as config]
            [manager-svc.opencode :as opencode]
            [lambda.uuid :as uuid]
            [manager-svc.signing :as signing])
  (:import [java.net URLEncoder]
           [java.nio.charset StandardCharsets]
           [java.util UUID]))

(def workspace-dir "/session/workspace")
(def conversation-label :conversation)
(def password-purpose "session")

(defn parse-id
  [value]
  (cond
    (uuid? value) value
    (string? value) (try (UUID/fromString value) (catch IllegalArgumentException _ nil))
    :else nil))

(def host-separator
  "--")

(def max-host-label
  63)

(defn space-session-id
  "The one session of a space: of a team's, or (team-id nil) of one the
   tenant opens to several teams."
  [tenant team-id space-id]
  (uuid/named (str "space-session:" tenant "/" team-id "/" space-id)))

(defn space-host-label
  "The readable host label of a space's session, or nil when the session is
   no space or its names don't make one (too long, or holding the separator)."
  [{:keys [tenant team-id labels]}]
  (when-let [space
             (:space labels)]
    (let [parts
          (if (:space-teams labels) [space tenant] [space team-id tenant])

          label
          (string/join host-separator parts)]
      (when (and (every? #(and (string? %) (seq %) (not (string/includes? % host-separator))) parts)
                 (<= (count label) max-host-label))
        label))))

(defn session-host
  "The host people reach a session at: a space's readable one, else its id's."
  [settings session]
  (if-let [label
           (space-host-label session)]
    (str label "." (:domain settings))
    (config/session-host settings (:id session))))

(defn session-url
  "The public URL of a session, given the session or only its id."
  [settings session]
  (config/public-url settings (if (map? session)
                                (session-host settings session)
                                (config/session-host settings session))))

(defn manager-url
  [settings path]
  (str (config/public-url settings (:domain settings)) path))

(defn entry-path
  "Where a person enters the session. {:conversation :run} name the
   conversation to open and, in a space, the run whose folder it is in."
  ([session]
   (entry-path session nil))
  ([{:keys [id sub]} {:keys [conversation run]}]
   (let [query
         (string/join "&" (cond-> []
                            conversation (conj (str "conversation=" conversation))
                            run (conj (str "run=" run))))]
     (str "/sessions/" (URLEncoder/encode (str sub) StandardCharsets/UTF_8) "/" id
          (when (seq query) (str "?" query))))))

(defn entry-url
  ([settings session]
   (entry-url settings session nil))
  ([settings session target]
   (manager-url settings (entry-path session target))))

(defn page-path
  "The session's page in the UI, under its tenant."
  [{:keys [id tenant]}]
  (str "/" (URLEncoder/encode (str tenant) StandardCharsets/UTF_8) "/sessions/" id))

(defn manager-page
  [settings session]
  (manager-url settings (page-path session)))

(defn run-directory
  "The folder of a run on a space's server."
  [run-id]
  (str workspace-dir "/runs/" run-id))

(defn open-path
  ([session]
   (open-path session nil))
  ([session conversation]
   (open-path session conversation nil))
  ([session conversation directory]
   (opencode/web-path (or directory workspace-dir)
                      (or conversation
                          (get-in session [:labels conversation-label])))))

(defn session-id-from-host
  [settings host]
  (let [hostname
        (string/lower-case (first (string/split (str host) #":")))

        suffix
        (str "." (string/lower-case (:domain settings)))]
    (when (string/ends-with? hostname suffix)
      (let [label
            (subs hostname 0 (- (count hostname) (count suffix)))

            [space & more]
            (string/split label (re-pattern host-separator))]
        (or (parse-id label)
            (case (count more)
              2 (space-session-id (second more) (first more) space)
              1 (space-session-id (first more) nil space)
              nil))))))

(defn secret-key
  "The session's OpenCode server password."
  [settings session-id]
  (signing/derived-key settings password-purpose session-id))
