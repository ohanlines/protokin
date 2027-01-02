(ns protokin.app.registry
  (:require
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [protokin.system.sheets :as sheets])
  (:import
   (java.time Instant)))

;; Registry columns: A user_id, B username, C spreadsheet_id, D connected_at,
;; E provider, F approved? (checkbox, ticked by the bot owner).
(def ^:private registry-range "Registry!A2:F")

(def provider
  "Provider code written to Registry column E. Only Telegram exists so far."
  "tg")

(def default-ttl-ms
  "How long the in-memory cache is trusted before the Registry Sheet is read again,
   so ticking or unticking approved? takes effect within this window."
  60000)

(defn- now-ms [] (System/currentTimeMillis))

(defn cache-state
  "Cache atom contents: user_id -> record, plus when it was loaded."
  [users]
  {:users users :loaded-at (now-ms)})

(defn make-registry
  "Create a user_id -> record store backed by a Registry Google Sheet
   and an in-memory atom cache."
  [sheets-client registry-sheet-id]
  {:sheets-client     sheets-client
   :registry-sheet-id registry-sheet-id
   :ttl-ms            default-ttl-ms
   :cache             (atom (cache-state {}))})

(defn- cell
  [row idx]
  (some-> (nth row idx nil) str str/trim not-empty))

(defn- rows->map
  "Rows keyed by user_id. Rows without a spreadsheet_id (pending users) are kept;
   rows for other providers are skipped. A blank provider means Telegram."
  [rows]
  (reduce-kv
   (fn [acc idx row]
     (let [uid  (cell row 0)
           prov (or (cell row 4) provider)]
       (if (and uid (= provider prov))
         (assoc acc uid {:spreadsheet-id (cell row 2)
                         :username       (or (cell row 1) "")
                         :connected-at   (or (cell row 3) "")
                         :approved?      (sheets/truthy-checkbox? (nth row 5 nil))
                         :row-number     (+ 2 idx)})
         acc)))
   {}
   (vec rows)))

(defn refresh-cache!
  "Load all user records from the Registry Sheet into the in-memory atom cache."
  [{:keys [sheets-client registry-sheet-id cache]}]
  (let [rows    (sheets/get-values sheets-client registry-sheet-id registry-range)
        mapping (rows->map rows)]
    (reset! cache (cache-state mapping))
    mapping))

(defn- stale?
  [{:keys [cache ttl-ms]}]
  (> (- (now-ms) (or (:loaded-at @cache) 0))
     (or ttl-ms default-ttl-ms)))

(defn lookup-user
  "Resolve telegram_user_id -> {:spreadsheet-id :approved? ...} or nil.
   Reads the Registry Sheet when the cache is stale or the user is unknown."
  [{:keys [cache] :as registry} telegram-user-id]
  (when telegram-user-id
    (let [uid (str telegram-user-id)]
      (if-let [user (and (not (stale? registry))
                         (get-in @cache [:users uid]))]
        user
        (get (refresh-cache! registry) uid)))))

(defn lookup-spreadsheet-id
  [registry telegram-user-id]
  (:spreadsheet-id (lookup-user registry telegram-user-id)))

(defn ensure-pending-user!
  "Add [user_id, username, '', '', provider, FALSE] when the user has no row yet.
   Never touches an existing row. Returns {:created? bool :user record}."
  [{:keys [sheets-client registry-sheet-id] :as registry} {:keys [telegram-user-id username]}]
  (if-let [user (lookup-user registry telegram-user-id)]
    {:created? false :user user}
    (do
      (sheets/append-rows! sheets-client registry-sheet-id "Registry!A:F"
                           [[(str telegram-user-id) (or username "") "" "" provider false]]
                           {:checkbox-col "F"})
      {:created? true
       :user     (or (get (refresh-cache! registry) (str telegram-user-id))
                     {:approved? false :username (or username "")})})))

(defn register-user!
  "Write username, spreadsheet_id and connected_at (columns B-D) to the user's row
   and update the in-memory cache. Never writes provider or approved?, so a user
   cannot approve themselves."
  [{:keys [sheets-client registry-sheet-id cache] :as registry}
   {:keys [telegram-user-id username spreadsheet-id]}]
  (let [uid      (str telegram-user-id)
        uname    (or username "")
        now-iso  (str (Instant/now))
        existing (lookup-user registry uid)]
    (if-let [row-num (:row-number existing)]
      (do
        (sheets/update-values! sheets-client registry-sheet-id
                               (str "Registry!B" row-num ":D" row-num)
                               [[uname spreadsheet-id now-iso]])
        (swap! cache update-in [:users uid] merge {:spreadsheet-id spreadsheet-id
                                                   :username       uname
                                                   :connected-at   now-iso}))
      (do
        (sheets/append-rows! sheets-client registry-sheet-id "Registry!A:F"
                             [[uid uname spreadsheet-id now-iso provider false]]
                             {:checkbox-col "F"})
        (refresh-cache! registry)))
    {:telegram-user-id uid
     :spreadsheet-id   spreadsheet-id
     :connected-at     now-iso}))

;; ---------------------------------------------------------------------------
;; Component

(defrecord Registry [config sheets-client registry-sheet-id cache ttl-ms]
  component/Lifecycle
  (start [this]
    (if cache
      this
      (let [this' (assoc this
                         :registry-sheet-id (:registry-sheet-id config)
                         :ttl-ms default-ttl-ms
                         :cache (atom {}))]
        (when (:startup-checks? config)
          (let [mapping (try
                          (refresh-cache! this')
                          (catch Exception e
                            (throw (ex-info "Registry: could not read the Registry sheet (check REGISTRY_SHEET_ID and that it is shared with the Service Account)"
                                            {:component :registry
                                             :status    (:status (ex-data e))}
                                            e))))]
            (log/info "Registry: loaded" {:users    (count mapping)
                                          :approved (count (filter :approved? (vals mapping)))})))
        this')))
  (stop [this]
    (assoc this :cache nil)))

(defn new-registry
  []
  (component/using (map->Registry {})
                   {:config        :config
                    :sheets-client :sheets}))
