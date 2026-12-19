(ns protokin.app.registry
  (:require
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [protokin.system.sheets :as sheets])
  (:import
   (java.time Instant)))

(def ^:private registry-range "Registry!A2:D")

(defn make-registry
  "Create a Model 1 user_id -> spreadsheet_id store backed by a Registry Google Sheet
   and an in-memory atom cache."
  [sheets-client registry-sheet-id]
  {:sheets-client     sheets-client
   :registry-sheet-id registry-sheet-id
   :cache             (atom {})})

(defn- rows->map
  [rows]
  (reduce-kv
   (fn [acc idx row]
     (let [uid          (some-> (nth row 0 nil) str str/trim not-empty)
           username     (or (some-> (nth row 1 nil) str str/trim) "")
           sid          (some-> (nth row 2 nil) str str/trim not-empty)
           connected-at (or (some-> (nth row 3 nil) str str/trim) "")]
       (if (and uid sid)
         (assoc acc uid {:spreadsheet-id sid
                         :username       username
                         :connected-at   connected-at
                         :row-number     (+ 2 idx)})
         acc)))
   {}
   (vec rows)))

(defn refresh-cache!
  "Load all user mappings from the Registry Sheet into the in-memory atom cache."
  [{:keys [sheets-client registry-sheet-id cache]}]
  (let [rows    (sheets/get-values sheets-client registry-sheet-id registry-range)
        mapping (rows->map rows)]
    (reset! cache mapping)
    mapping))

(defn lookup-spreadsheet-id
  "Resolve telegram_user_id -> spreadsheet_id using cache first, falling back to Registry Sheet."
  [{:keys [cache] :as registry} telegram-user-id]
  (when telegram-user-id
    (let [uid (str telegram-user-id)]
      (or (get-in @cache [uid :spreadsheet-id])
          (do
            (refresh-cache! registry)
            (get-in @cache [uid :spreadsheet-id]))))))

(defn register-user!
  "Persist [telegram_user_id, username, spreadsheet_id, connected_at] to Registry Sheet
   and update the in-memory cache."
  [{:keys [sheets-client registry-sheet-id cache] :as registry}
   {:keys [telegram-user-id username spreadsheet-id]}]
  (let [uid      (str telegram-user-id)
        uname    (or username "")
        now-iso  (str (Instant/now))
        existing (or (get @cache uid)
                     (get (refresh-cache! registry) uid))
        row-data [uid uname spreadsheet-id now-iso]]
    (if-let [row-num (:row-number existing)]
      (do
        (sheets/update-values! sheets-client registry-sheet-id
                               (str "Registry!A" row-num ":D" row-num)
                               [row-data])
        (swap! cache assoc uid {:spreadsheet-id spreadsheet-id
                                :username       uname
                                :connected-at   now-iso
                                :row-number     row-num}))
      (do
        (sheets/append-rows! sheets-client registry-sheet-id "Registry!A:D" [row-data])
        (refresh-cache! registry)))
    {:telegram-user-id uid
     :spreadsheet-id   spreadsheet-id
     :connected-at     now-iso}))

;; ---------------------------------------------------------------------------
;; Component

(defrecord Registry [config sheets-client registry-sheet-id cache]
  component/Lifecycle
  (start [this]
    (if cache
      this
      (let [this' (assoc this
                         :registry-sheet-id (:registry-sheet-id config)
                         :cache (atom {}))]
        (when (:startup-checks? config)
          (let [mapping (try
                          (refresh-cache! this')
                          (catch Exception e
                            (throw (ex-info "Registry: could not read the Registry sheet (check REGISTRY_SHEET_ID and that it is shared with the Service Account)"
                                            {:component :registry
                                             :status    (:status (ex-data e))}
                                            e))))]
            (log/info "Registry: loaded" {:users (count mapping)})))
        this')))
  (stop [this]
    (assoc this :cache nil)))

(defn new-registry
  []
  (component/using (map->Registry {})
                   {:config        :config
                    :sheets-client :sheets}))
