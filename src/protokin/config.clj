(ns protokin.config
  (:require
    [charred.api :as json]
    [clojure.string :as str]))

(defn- env
  [k]
  (some-> (System/getenv k) str/trim not-empty))

(defn parse-sa-json
  "Parse Google Service Account JSON string into a keywordized map."
  [raw-json]
  (when (seq raw-json)
    (json/read-json raw-json :key-fn keyword)))

(defn load-config
  "Load runtime configuration from environment variables."
  []
  (let [sa-raw (env "SA_JSON")
        sa-map (try
                 (parse-sa-json sa-raw)
                 (catch Exception _ nil))
        port-raw (env "PORT")]
    {:bot-token (or (env "BOT_TOKEN") (env "TELEGRAM_BOT_TOKEN"))
     :webhook-secret (env "WEBHOOK_SECRET")
     :registry-sheet-id (env "REGISTRY_SHEET_ID")
     :sa-json sa-raw
     :sa-client-email (or (env "SA_CLIENT_EMAIL") (:client_email sa-map))
     :template-sheet-url (env "TEMPLATE_SHEET_URL")
     :timezone (or (env "DEFAULT_TIMEZONE") "Asia/Jakarta")
     :port (if port-raw
             (try
               (Integer/parseInt port-raw)
               (catch NumberFormatException _ 8080))
             8080)}))

(defn validate-config!
  "Validate required configuration fields. Throws ex-info with missing keys."
  [cfg]
  (let [required [:bot-token :webhook-secret :registry-sheet-id :sa-json]
        missing (filterv #(not (seq (get cfg %))) required)]
    (when (seq missing)
      (throw (ex-info (str "Missing required configuration env vars: "
                           (str/join ", " (map (comp str/upper-case #(str/replace % "-" "_") name) missing)))
                      {:missing missing})))
    (when-not (try (parse-sa-json (:sa-json cfg)) (catch Exception _ nil))
      (throw (ex-info "Invalid SA_JSON: must be valid JSON" {:key :sa-json})))
    cfg))
