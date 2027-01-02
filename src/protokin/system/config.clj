(ns protokin.system.config
  (:require
   [charred.api :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(def env-vars
  "Env vars the app reads. :required? vars must be set for the system to start."
  [{:name "BOT_TOKEN"          :required? true :alias "TELEGRAM_BOT_TOKEN"}
   {:name "WEBHOOK_SECRET"     :required? true}
   {:name "REGISTRY_SHEET_ID"  :required? true}
   {:name "SA_JSON"            :required? true}
   {:name "TEMPLATE_SHEET_URL" :required? false}
   {:name "SA_CLIENT_EMAIL"    :required? false}
   {:name "ADMIN_CHAT_ID"      :required? false}
   {:name "DEFAULT_TIMEZONE"   :required? false}
   {:name "PORT"               :required? false}
   {:name "STARTUP_CHECKS"     :required? false}
   {:name "APP_VERSION"        :required? false}
   {:name "APP_COMMIT"         :required? false}])

(defn- lookup
  [env-map k]
  (some-> (get env-map k) str str/trim not-empty))

(defn parse-sa-json
  "Parse Google Service Account JSON string into a keywordized map."
  [raw-json]
  (when (seq raw-json)
    (json/read-json raw-json :key-fn keyword)))

(defn read-dotenv
  "Parse a .env file into a {\"KEY\" \"value\"} map. Returns {} when the file is missing.
   Splits on the first `=`, skips blank lines and # comments, strips matching surrounding
   quotes. Escape sequences are kept verbatim (SA_JSON's \\n must stay escaped for JSON)."
  [path]
  (let [f (io/file path)]
    (if-not (.exists f)
      {}
      (->> (str/split-lines (slurp f))
           (map str/trim)
           (remove #(or (str/blank? %) (str/starts-with? % "#")))
           (keep (fn [line]
                   (let [[k v] (str/split (str/replace line #"^export\s+" "") #"=" 2)
                         k (str/trim k)
                         v (str/trim (or v ""))
                         v (if (and (>= (count v) 2)
                                    (#{\" \'} (first v))
                                    (= (first v) (last v)))
                             (subs v 1 (dec (count v)))
                             v)]
                     (when (seq k) [k v]))))
           (into {})))))

(defn load-config
  "Build runtime configuration from an env map (defaults to the process environment)."
  ([] (load-config (System/getenv)))
  ([env-map]
   (let [env      (partial lookup env-map)
         sa-raw   (env "SA_JSON")
         sa-map   (try
                    (parse-sa-json sa-raw)
                    (catch Exception _ nil))
         port-raw (env "PORT")]
     {:bot-token          (or (env "BOT_TOKEN") (env "TELEGRAM_BOT_TOKEN"))
      :webhook-secret     (env "WEBHOOK_SECRET")
      :registry-sheet-id  (env "REGISTRY_SHEET_ID")
      :sa-json            sa-raw
      :sa-client-email    (or (env "SA_CLIENT_EMAIL") (:client_email sa-map))
      :template-sheet-url (env "TEMPLATE_SHEET_URL")
      :admin-chat-id      (env "ADMIN_CHAT_ID")
      :timezone           (or (env "DEFAULT_TIMEZONE") "Asia/Jakarta")
      :startup-checks?    (not= "false" (some-> (env "STARTUP_CHECKS") str/lower-case))
      ;; Set by scripts/deploy.sh from the release tag; "dev" when run locally.
      :app-version        (or (env "APP_VERSION") "dev")
      :app-commit         (env "APP_COMMIT")
      :port               (if port-raw
                            (try
                              (Integer/parseInt port-raw)
                              (catch NumberFormatException _ 8080))
                            8080)})))

(defn env-report
  "Report which env vars are set in env-map. Never includes values.
   Returns a seq of {:name :required? :status (:set | :set-via-alias | :missing)}."
  [env-map]
  (for [{:keys [name required? alias]} env-vars]
    {:name name
     :required? required?
     :status (cond
               (lookup env-map name) :set
               (and alias (lookup env-map alias)) :set-via-alias
               :else :missing)
     :alias alias}))

(defn print-env-report
  [env-map]
  (doseq [{:keys [name required? status alias]} (env-report env-map)]
    (println
     (format "%-20s %-8s %s"
             name
             (case status :missing (if required? "MISSING" "unset") "ok")
             (cond-> (if required? "required" "optional")
               (= status :set-via-alias) (str ", via " alias))))))

(defn validate-config!
  "Validate required configuration fields. Throws ex-info with missing keys."
  [cfg]
  (let [required [:bot-token :webhook-secret :registry-sheet-id :sa-json]
        missing  (filterv #(not (seq (get cfg %))) required)]
    (when (seq missing)
      (throw (ex-info (str "Missing required configuration env vars: "
                           (str/join ", " (map (comp str/upper-case #(str/replace % "-" "_") name) missing)))
                      {:missing missing})))
    (when-not (try (parse-sa-json (:sa-json cfg)) (catch Exception _ nil))
      (throw (ex-info "Invalid SA_JSON: must be valid JSON" {:key :sa-json})))
    cfg))
