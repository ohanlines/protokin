(ns protokin.system.sheets
  (:require
   [charred.api :as json]
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [hato.client :as hc])
  (:import
   (com.google.auth.oauth2 GoogleCredentials)
   (java.io ByteArrayInputStream)
   (java.lang AutoCloseable)
   (java.net URLEncoder)
   (java.nio.charset StandardCharsets)))

(def ^:private sheets-scope "https://www.googleapis.com/auth/spreadsheets")
(def ^:private base-url "https://sheets.googleapis.com/v4/spreadsheets")

(defn make-http-client
  []
  (hc/build-http-client {:connect-timeout 5000
                         :redirect-policy :normal}))

(defn credentials-from-json
  "Build refreshable GoogleCredentials from Service Account JSON string."
  [^String sa-json]
  (with-open [in (ByteArrayInputStream. (.getBytes sa-json StandardCharsets/UTF_8))]
    (-> (GoogleCredentials/fromStream in)
        (.createScoped [sheets-scope]))))

(defn access-token
  "Return a valid OAuth2 bearer token string, refreshing if expired."
  [^GoogleCredentials creds]
  (locking creds
    (.refreshIfExpired creds)
    (.. creds getAccessToken getTokenValue)))

(defn- url-encode
  [^String s]
  (-> (URLEncoder/encode s StandardCharsets/UTF_8)
      (str/replace "+" "%20")))

(defn- sheets-request!
  [{:keys [http-client credentials]} method path & [{:keys [query-params body]}]]
  (let [token  (access-token credentials)
        resp   (hc/request
                (cond-> {:method method
                         :url (str base-url path)
                         :http-client http-client
                         :headers {"Authorization" (str "Bearer " token)
                                   "Content-Type" "application/json"}
                         :timeout 10000
                         :throw-exceptions? false}
                  query-params (assoc :query-params query-params)
                  body         (assoc :body (json/write-json-str body))))
        status (:status resp)
        parsed (when (seq (:body resp))
                 (try
                   (json/read-json (:body resp) :key-fn keyword)
                   (catch Exception _
                     {:raw (:body resp)})))]
    (if (<= 200 status 299)
      parsed
      (throw (ex-info (str "Google Sheets API error: HTTP " status)
                      {:status status
                       :path   path
                       :error  parsed})))))

(defn get-metadata
  "Fetch spreadsheet title and sheet properties."
  [client spreadsheet-id]
  (sheets-request! client :get (str "/" spreadsheet-id)
                   {:query-params {"fields" "properties.title,sheets.properties"}}))

(defn get-values
  "Read cell values for an A1 range (e.g. \"Transactions!A2:K\"). Returns vector of rows.
   Values are formatted strings by default; pass {:unformatted? true} to get raw numbers
   and booleans (checkboxes as true/false, amounts as numbers)."
  ([client spreadsheet-id range-a1]
   (get-values client spreadsheet-id range-a1 nil))
  ([client spreadsheet-id range-a1 {:keys [unformatted?]}]
   (let [resp (sheets-request! client :get (str "/" spreadsheet-id "/values/" (url-encode range-a1))
                               (when unformatted?
                                 {:query-params {"valueRenderOption" "UNFORMATTED_VALUE"}}))]
     (vec (or (:values resp) [])))))

(defn update-values!
  "Overwrite values in a specific A1 range."
  [client spreadsheet-id range-a1 rows]
  (sheets-request! client :put (str "/" spreadsheet-id "/values/" (url-encode range-a1))
                   {:query-params {"valueInputOption" "USER_ENTERED"}
                    :body         {:values rows}}))

(defn- sheet-id-by-title
  [client spreadsheet-id title]
  (let [meta (get-metadata client spreadsheet-id)]
    (some (fn [s]
            (when (= title (get-in s [:properties :title]))
              (get-in s [:properties :sheetId])))
          (:sheets meta))))

;; [spreadsheet-id tab-title] -> numeric sheetId. Tab ids are stable, so this saves a
;; metadata read on every append; an entry is dropped when a request using it fails.
(defonce ^:private sheet-id-cache (atom {}))

(defn- cached-sheet-id
  [client spreadsheet-id title]
  (let [k [spreadsheet-id title]]
    (or (get @sheet-id-cache k)
        (when-let [id (sheet-id-by-title client spreadsheet-id title)]
          (swap! sheet-id-cache assoc k id)
          id))))

(defn- a1-tab-title
  "Tab title of an A1 range: \"'My Tab'!A:B\" -> \"My Tab\"."
  [range-a1]
  (let [tab (first (str/split range-a1 #"!" 2))]
    (if (and (str/starts-with? tab "'") (str/ends-with? tab "'") (> (count tab) 1))
      (str/replace (subs tab 1 (dec (count tab))) "''" "'")
      tab)))

(defn- column-index
  "0-based index of a column letter: \"A\" -> 0, \"I\" -> 8, \"AA\" -> 26."
  [letters]
  (dec (reduce (fn [acc ch] (+ (* acc 26) (inc (- (int ch) (int \A)))))
               0
               (str/upper-case letters))))

(defn- a1-start-column
  "0-based index of the first column of an A1 range: \"Transactions!A:K\" -> 0."
  [range-a1]
  (column-index (second (re-find #"!?\$?([A-Za-z]+)[^!]*$" range-a1))))

(defn- updated-start-row
  "0-based index of the first row written by an append, from updates.updatedRange
   (e.g. \"Transactions!A5:K7\" -> 4)."
  [updated-range]
  (some->> updated-range
           (re-find #"![A-Za-z]+(\d+)")
           second
           parse-long
           dec))

(defn- boolean-row-runs
  "[start end) row offsets of consecutive rows whose value at col-offset is a boolean."
  [rows col-offset]
  (->> rows
       (map-indexed (fn [i row] [i (boolean? (nth row col-offset nil))]))
       (partition-by second)
       (keep (fn [run]
               (when (second (first run))
                 [(ffirst run) (inc (first (last run)))])))))

(defn- add-checkboxes!
  "Put a checkbox (BOOLEAN data validation) on checkbox-col for the appended rows that
   hold a boolean there. Rows with any other value (e.g. blank Budget rows) are left alone."
  [client spreadsheet-id range-a1 rows checkbox-col updated-range]
  (let [title      (a1-tab-title range-a1)
        col        (column-index checkbox-col)
        col-offset (- col (a1-start-column range-a1))
        start-row  (updated-start-row updated-range)
        runs       (boolean-row-runs rows col-offset)]
    (when (and start-row (seq runs))
      (try
        (let [sheet-id (cached-sheet-id client spreadsheet-id title)]
          (when-not sheet-id
            (throw (ex-info "Tab not found" {:title title})))
          (sheets-request! client :post (str "/" spreadsheet-id ":batchUpdate")
                           {:body {:requests
                                   (mapv (fn [[from to]]
                                           {:setDataValidation
                                            {:range {:sheetId          sheet-id
                                                     :startRowIndex    (+ start-row from)
                                                     :endRowIndex      (+ start-row to)
                                                     :startColumnIndex col
                                                     :endColumnIndex   (inc col)}
                                             :rule  {:condition {:type "BOOLEAN"}
                                                     :strict    true}}})
                                         runs)}}))
        (catch Exception e
          ;; The rows are already written; a missing checkbox must not fail the caller.
          (swap! sheet-id-cache dissoc [spreadsheet-id title])
          (log/warn e "Could not add checkboxes after append"
                    {:spreadsheet-id spreadsheet-id :range updated-range :col checkbox-col}))))))

(defn append-rows!
  "Append rows after the last row with data in range-a1, in a single batch call (USER_ENTERED).
   Uses OVERWRITE: rows are written into the existing empty rows below the data (keeping
   their formatting and data validation) instead of inserting new rows. The sheet only
   grows when it runs out of rows. Any value in the empty rows (e.g. a FALSE checkbox)
   counts as data, so appends land after it: keep checkbox columns blank in the template.

   opts :checkbox-col (column letter, e.g. \"I\"): after the append, turn that column into
   a checkbox on every appended row whose value there is a boolean (one extra batchUpdate)."
  ([client spreadsheet-id range-a1 rows]
   (append-rows! client spreadsheet-id range-a1 rows nil))
  ([client spreadsheet-id range-a1 rows {:keys [checkbox-col]}]
   (when (seq rows)
     (let [resp (sheets-request! client :post (str "/" spreadsheet-id "/values/" (url-encode range-a1) ":append")
                                 {:query-params {"valueInputOption" "USER_ENTERED"
                                                 "insertDataOption" "OVERWRITE"}
                                  :body         {:values rows}})]
       (when checkbox-col
         (add-checkboxes! client spreadsheet-id range-a1 rows checkbox-col
                          (get-in resp [:updates :updatedRange])))
       resp))))

(defn verify-sheet!
  "Verify the Service Account can read the spreadsheet, the Transactions tab exists,
   and the Service Account has Editor write access."
  [client spreadsheet-id]
  (try
    (let [meta        (get-metadata client spreadsheet-id)
          title       (get-in meta [:properties :title])
          sheet-names (set (map #(get-in % [:properties :title]) (:sheets meta)))]
      (if-not (contains? sheet-names "Transactions")
        {:ok     false
         :reason "Missing 'Transactions' tab. Please make a copy of the Master Template Sheet."}
        (let [a1-rows (get-values client spreadsheet-id "Transactions!A1:A1")
              a1-val  (or (ffirst a1-rows) "Timestamp")]
          ;; Idempotently write back Transactions!A1 to verify Editor permission.
          (update-values! client spreadsheet-id "Transactions!A1:A1" [[a1-val]])
          {:ok     true
           :title  title
           :sheets sheet-names})))
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [status]} (ex-data e)]
        (log/warn e "verify-sheet! failed" {:spreadsheet-id spreadsheet-id :status status})
        {:ok     false
         :status status
         :reason (case status
                   403 "Permission denied. Please share your Google Sheet as Editor with the bot's Service Account."
                   404 "Spreadsheet not found. Check the URL or ID."
                   (str "Google Sheets verification failed (HTTP " (or status "error") ")."))}))
    (catch Exception e
      (log/error e "Unexpected verify-sheet! error" {:spreadsheet-id spreadsheet-id})
      {:ok     false
       :reason "Could not connect to Google Sheets right now. Please try again."})))

(defn- delete-row-indices!
  "Delete 0-based row indices from a specific tab using descending order batchUpdate."
  [client spreadsheet-id sheet-id row-indices]
  (when (seq row-indices)
    (let [requests (->> row-indices
                        (sort >)
                        (mapv (fn [idx]
                                {:deleteDimension
                                 {:range {:sheetId    sheet-id
                                          :dimension  "ROWS"
                                          :startIndex idx
                                          :endIndex   (inc idx)}}})))]
      (sheets-request! client :post (str "/" spreadsheet-id ":batchUpdate")
                       {:body {:requests requests}}))))

(defn delete-by-msg-id!
  "Delete all rows in Transactions whose column K (Msg_ID) matches msg-id.
   If msg-id is nil, deletes all rows matching the last recorded non-empty Msg_ID.
   Returns {:deleted n :msg-id target-id}."
  [client spreadsheet-id msg-id]
  (let [sheet-id  (sheet-id-by-title client spreadsheet-id "Transactions")
        col-k     (get-values client spreadsheet-id "Transactions!K:K")
        target-id (or (some-> msg-id str not-empty)
                      (->> (drop 1 col-k)
                           (map first)
                           (map #(some-> % str str/trim not-empty))
                           (filter some?)
                           last))]
    (if (or (nil? sheet-id) (nil? target-id))
      {:deleted 0 :msg-id nil}
      (let [matching-indices (->> col-k
                                  (map-indexed vector)
                                  (drop 1)
                                  (keep (fn [[idx row]]
                                          (when (= target-id (some-> (first row) str str/trim))
                                            idx)))
                                  vec)]
        (if (seq matching-indices)
          (do
            (delete-row-indices! client spreadsheet-id sheet-id matching-indices)
            {:deleted (count matching-indices)
             :msg-id  target-id})
          {:deleted 0 :msg-id target-id})))))

(defn- parse-number
  [v]
  (cond
    (number? v) (long (Math/round (double v)))
    (string? v) (let [cleaned (-> v
                                  (str/replace #"[^\d.-]" ""))]
                  (if (seq cleaned)
                    (try
                      (long (Math/round (Double/parseDouble cleaned)))
                      (catch Exception _ 0))
                    0))
    :else       0))

(defn truthy-checkbox?
  [v]
  (cond
    (boolean? v) v
    (string? v)  (= "TRUE" (str/upper-case (str/trim v)))
    :else        false))

(defn unpaid-cc-total
  "Compute current unpaid Credit Card total from Transactions!F2:I."
  [client spreadsheet-id]
  (let [rows (get-values client spreadsheet-id "Transactions!F2:I")]
    (reduce (fn [acc row]
              (let [amount  (parse-number (nth row 0 nil))
                    payment (some-> (nth row 2 nil) str str/trim)
                    paid?   (truthy-checkbox? (nth row 3 nil))]
                (if (and (= "Credit" payment) (not paid?))
                  (+ acc amount)
                  acc)))
            0
            rows)))

(defn- summarize-from-transactions
  [client spreadsheet-id target-month]
  (let [rows (get-values client spreadsheet-id "Transactions!C2:I")]
    (reduce (fn [acc row]
              (let [month      (some-> (nth row 0 nil) str str/trim)
                    entry-type (some-> (nth row 1 nil) str str/trim)
                    amount     (parse-number (nth row 3 nil))
                    payment    (some-> (nth row 5 nil) str str/trim)
                    paid?      (truthy-checkbox? (nth row 6 nil))
                    acc'       (if (and (= "Credit" payment) (not paid?))
                                 (update acc :unpaid-cc + amount)
                                 acc)]
                ;; Spending = Actual rows + ticked Plan bills (a paid bill has no Actual row).
                (if (and (= month target-month)
                         (or (str/blank? entry-type)
                             (= "Actual" entry-type)
                             (and (= "Plan" entry-type) paid? (not= "Budget" payment))))
                  (case payment
                    "Cash"   (update acc' :cash + amount)
                    "Debit"  (update acc' :debit + amount)
                    "Credit" (update acc' :credit + amount)
                    acc')
                  acc')))
            {:month target-month :cash 0 :debit 0 :credit 0 :unpaid-cc 0}
            rows)))

(defn read-monthly-summary
  "Read monthly Cash, Debit, Credit, and unpaid CC balance.
   Tries CC_&_Cashflow first (if present with expected layout) and falls back to Transactions."
  [client spreadsheet-id target-month]
  (let [cc-rows     (try
                      (get-values client spreadsheet-id "CC_&_Cashflow!A1:F20")
                      (catch Exception _ nil))
        unpaid-cell (some (fn [row]
                            (let [label (some-> (first row) str str/lower-case)]
                              (when (and label (str/includes? label "unpaid"))
                                (parse-number (second row)))))
                          cc-rows)
        month-row   (some (fn [row]
                            (let [cell (some-> (first row) str str/trim)]
                              (when (= cell target-month)
                                row)))
                          cc-rows)]
    (if (and month-row (>= (count month-row) 4))
      {:month     target-month
       :cash      (parse-number (nth month-row 1 0))
       :debit     (parse-number (nth month-row 2 0))
       :credit    (parse-number (nth month-row 3 0))
       :unpaid-cc (or unpaid-cell (unpaid-cc-total client spreadsheet-id))}
      (summarize-from-transactions client spreadsheet-id target-month))))

;; ---------------------------------------------------------------------------
;; Components

(defrecord HttpClient [client]
  component/Lifecycle
  (start [this]
    (if client
      this
      (assoc this :client (make-http-client))))
  (stop [this]
    (when (instance? AutoCloseable client)
      (.close ^AutoCloseable client))
    (assoc this :client nil)))

(defn new-http-client
  []
  (map->HttpClient {}))

(defrecord SheetsClient [config http http-client credentials]
  ;; `http-client` and `credentials` are the keys the request fns destructure.
  component/Lifecycle
  (start [this]
    (if credentials
      this
      (let [creds (try
                    (credentials-from-json (:sa-json config))
                    (catch Exception e
                      (throw (ex-info "Sheets: could not build credentials from SA_JSON"
                                      {:component :sheets} e))))]
        (when (:startup-checks? config)
          (try
            (access-token creds)
            (catch Exception e
              (throw (ex-info "Sheets: Service Account could not fetch an access token (check SA_JSON)"
                              {:component :sheets} e))))
          (log/info "Sheets: Service Account token OK"))
        (assoc this
               :http-client (:client http)
               :credentials creds))))
  (stop [this]
    (assoc this :http-client nil :credentials nil)))

(defn new-sheets-client
  []
  (component/using (map->SheetsClient {})
                   {:config :config
                    :http   :http-client}))
