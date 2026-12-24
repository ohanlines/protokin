(ns protokin.app.handler
  (:require
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [io.pedestal.interceptor :refer [interceptor]]
   [protokin.app.interceptors :refer [json-response]]
   [protokin.app.parser :as parser]
   [protokin.app.rab :as rab]
   [protokin.app.registry :as registry]
   [protokin.system.sheets :as sheets]
   [protokin.system.telegram :as telegram])
  (:import
   (java.time Instant YearMonth ZoneId)
   (java.time.format DateTimeFormatter DateTimeParseException)))

(defn- now-jakarta-timestamp
  [timezone]
  (let [zone (ZoneId/of (or timezone "Asia/Jakarta"))]
    (.format (.atZone (Instant/now) zone)
             DateTimeFormatter/ISO_OFFSET_DATE_TIME)))

(defn- current-month
  [timezone]
  (.format (YearMonth/now (ZoneId/of (or timezone "Asia/Jakarta")))
           (DateTimeFormatter/ofPattern "yyyy-MM")))

(defn- valid-month-or-current
  [raw-month timezone]
  (if (seq raw-month)
    (try
      (.format (YearMonth/parse (str/trim raw-month))
               (DateTimeFormatter/ofPattern "yyyy-MM"))
      (catch DateTimeParseException _
        nil))
    (current-month timezone)))

(defn- valid-month-or-next
  [raw-month timezone]
  (if (seq raw-month)
    (valid-month-or-current raw-month timezone)
    (.format (.plusMonths (YearMonth/now (ZoneId/of (or timezone "Asia/Jakarta"))) 1)
             (DateTimeFormatter/ofPattern "yyyy-MM"))))

(defn- handle-start!
  [{:keys [telegram config]} {:keys [chat-id]}]
  (let [template-url (or (:template-sheet-url config)
                         "(Ask the bot admin for the Master Template URL)")
        sa-email     (or (:sa-client-email config)
                         "(Service Account email not configured)")]
    (telegram/send-message!
     telegram chat-id
     (str "👋 <b>Welcome to Protokin!</b>\n\n"
          "Track expenses directly to your own private Google Sheet.\n\n"
          "<b>Setup (once):</b>\n"
          "1. Open the Master Template and click <b>File → Make a copy</b>:\n"
          (telegram/html-escape template-url) "\n"
          "In the copy dialog you can change the <b>Folder</b> to save it anywhere in your Drive.\n"
          "2. Share your copy as <b>Editor</b> with:\n"
          "<code>" (telegram/html-escape sa-email) "</code>\n"
          "3. Link your sheet:\n"
          "<code>/connect &lt;your-google-sheet-url&gt;</code>\n\n"
          "<b>Log expenses (multi-line supported):</b>\n"
          "<code>kopi susu 25k\n"
          "grab ke kantor 45.000 transport cash\n"
          "netflix 186k ent cc</code>\n\n"
          "<b>Commands:</b> /connect, /undo, /summary, /importrab, /categories"))))

(defn- handle-categories!
  [{:keys [telegram]} {:keys [chat-id]}]
  (telegram/send-message!
   telegram chat-id
   (str "<b>Available Categories</b>\n"
        (telegram/html-escape (parser/categories-help-text)))
   {:parse-mode "HTML"}))

(defn- handle-connect!
  [{:keys [sheets registry telegram]} {:keys [chat-id user-id username]} raw-args]
  (let [sid (parser/extract-spreadsheet-id raw-args)]
    (if-not sid
      (telegram/send-message!
       telegram chat-id
       "Please provide a valid Google Sheet URL or ID.\nExample: <code>/connect https://docs.google.com/spreadsheets/d/...</code>")
      (let [{:keys [ok title reason]} (sheets/verify-sheet! sheets sid)]
        (if-not ok
          (telegram/send-message! telegram chat-id (str "❌ " (telegram/html-escape reason)))
          (do
            (registry/register-user! registry {:telegram-user-id user-id
                                               :username         username
                                               :spreadsheet-id   sid})
            (telegram/send-message!
             telegram chat-id
             (str "✅ Connected to <b>" (telegram/html-escape (or title sid)) "</b>!\n"
                  "You can now send expense lines like:\n"
                  "<code>kopi 25k</code>"))))))))

(defn- handle-undo!
  [{:keys [sheets telegram]} {:keys [chat-id spreadsheet-id]}]
  (let [{:keys [deleted msg-id]} (sheets/delete-by-msg-id! sheets spreadsheet-id nil)]
    (if (pos? deleted)
      (telegram/send-message!
       telegram chat-id
       (str "↩️ Undid <b>" deleted "</b> "
            (if (= 1 deleted) "row" "rows")
            " (Msg_ID: <code>" (telegram/html-escape msg-id) "</code>)."))
      (telegram/send-message!
       telegram chat-id
       "Nothing to undo in your Transactions tab."))))

(defn- handle-summary!
  [{:keys [sheets telegram config]} {:keys [chat-id spreadsheet-id]} args]
  (let [month (valid-month-or-current (first args) (:timezone config))]
    (if-not month
      (telegram/send-message!
       telegram chat-id
       "Invalid month format. Use <code>/summary YYYY-MM</code> (e.g. <code>/summary 2026-12</code>).")
      (let [summary (sheets/read-monthly-summary sheets spreadsheet-id month)]
        (telegram/send-message! telegram chat-id (telegram/format-summary summary))))))

(defn- read-rab-templates
  "RAB_Templates rows, or nil when the tab is missing or unreadable."
  [sheets spreadsheet-id]
  (try
    (sheets/get-values sheets spreadsheet-id rab/templates-range {:unformatted? true})
    (catch clojure.lang.ExceptionInfo e
      (log/warn e "Could not read RAB_Templates" {:spreadsheet-id spreadsheet-id})
      nil)))

(defn- handle-importrab!
  [{:keys [sheets telegram config]} {:keys [chat-id user-id message-id text spreadsheet-id]} args]
  (let [tz    (:timezone config)
        month (valid-month-or-next (first args) tz)
        reply #(telegram/send-message! telegram chat-id %)]
    (if-not month
      (reply "Invalid month format. Use <code>/importrab YYYY-MM</code> (e.g. <code>/importrab 2027-01</code>), or just <code>/importrab</code> for next month.")
      (let [rows (read-rab-templates sheets spreadsheet-id)]
        (if (nil? rows)
          (reply "❌ Could not read the <b>RAB_Templates</b> tab. Make sure your sheet has it (see the Master Template).")
          (let [templates (rab/active-templates rows)]
            (if (empty? templates)
              (reply "No active rows in <b>RAB_Templates</b>. Tick <b>Active</b> on the bills you want to plan.")
              (let [existing          (rab/existing-plan-items
                                       (sheets/get-values sheets spreadsheet-id "Transactions!C2:E")
                                       month)
                    {:keys [already]
                     fresh :new}      (rab/split-new templates existing)
                    skipped           (when (seq already)
                                        (str "\n\nSkipped " (count already)
                                             (if (= 1 (count already)) " item" " items")
                                             " already planned for " month "."))]
                (if (empty? fresh)
                  (reply (str "RAB for <b>" month "</b> is already imported ("
                              (count already) " plan items). Nothing to add."))
                  (let [ts (now-jakarta-timestamp tz)]
                    ;; Audit trail: same Raw_Log-before-Transactions order as expenses.
                    (sheets/append-rows! sheets spreadsheet-id "Raw_Log!A:E"
                                         [[ts (str user-id) (str message-id) text "RAB"]])
                    (sheets/append-rows! sheets spreadsheet-id "Transactions!A:K"
                                         (rab/plan-rows fresh {:ts     ts
                                                               :month  month
                                                               :msg-id message-id}))
                    (reply (str "📋 <b>Imported " (count fresh)
                                (if (= 1 (count fresh)) " plan item" " plan items")
                                " for " month "</b> ("
                                (telegram/format-idr (reduce + 0 (map :amount fresh))) ")\n\n"
                                (->> fresh
                                     (map #(str "• " (telegram/html-escape (:item %))
                                                " — " (telegram/format-idr (:amount %))))
                                     (str/join "\n"))
                                skipped
                                "\n\nUse /undo to remove them."))))))))))))

(defn- expense->transaction-row
  [ts msg-id {:keys [date month entry-type item amount category payment paid? info]}]
  [ts
   date
   (str "'" month)
   entry-type
   item
   amount
   category
   payment
   paid?
   info
   (str msg-id)])

(defn- handle-expenses!
  [{:keys [sheets telegram config]} {:keys [chat-id user-id message-id text spreadsheet-id]}]
  (let [tz                       (:timezone config)
        zone                     (ZoneId/of (or tz "Asia/Jakarta"))
        ts                       (now-jakarta-timestamp tz)
        {:keys [entries errors]} (parser/parse-expenses text {:zone zone})
        parse-status             (cond
                                   (and (seq entries) (empty? errors)) "OK"
                                   (and (seq entries) (seq errors))    "PARTIAL"
                                   :else                               "FAILED")]
    ;; Write-ahead log first so raw Telegram messages are never lost.
    (sheets/append-rows! sheets spreadsheet-id "Raw_Log!A:E"
                         [[ts (str user-id) (str message-id) text parse-status]])
    (when (seq entries)
      (let [tx-rows (mapv #(expense->transaction-row ts message-id %) entries)]
        (sheets/append-rows! sheets spreadsheet-id "Transactions!A:K" tx-rows)))
    (let [unpaid-cc (if (seq entries)
                      (sheets/unpaid-cc-total sheets spreadsheet-id)
                      0)
          reply     (telegram/format-receipt entries errors unpaid-cc)]
      (telegram/send-message! telegram chat-id reply))))

(defn dispatch-update
  "Pedestal interceptor that routes commands or expense messages."
  [deps]
  (interceptor
   {:name  ::dispatch-update
    :enter (fn [context]
             (let [{:keys [chat-id chat-type user-id text spreadsheet-id] :as upd}
                   (:protokin/update context)]
               (when (and chat-id (= "private" chat-type) (seq text))
                 (if-let [{:keys [command args raw-args]} (parser/parse-command text)]
                   (case command
                     :start      (handle-start! deps upd)
                     :help       (handle-start! deps upd)
                     :categories (handle-categories! deps upd)
                     :connect    (handle-connect! deps upd raw-args)
                     (:undo :summary :importrab)
                     (if-not spreadsheet-id
                       (telegram/send-message!
                        (:telegram deps) chat-id
                        "You haven't connected a Google Sheet yet. Run /start first, then <code>/connect &lt;url&gt;</code>.")
                       (case command
                         :undo      (handle-undo! deps upd)
                         :summary   (handle-summary! deps upd args)
                         :importrab (handle-importrab! deps upd args)))
                     (telegram/send-message!
                      (:telegram deps) chat-id
                      "Unknown command. Use /start for help or send expense lines like <code>kopi 25k</code>."))
                   (if-not spreadsheet-id
                     (telegram/send-message!
                      (:telegram deps) chat-id
                      "You haven't connected a Google Sheet yet. Run /start first, then <code>/connect &lt;url&gt;</code>.")
                     (handle-expenses! deps upd))))
               (log/debug "Processed webhook update" {:user-id user-id :has-sheet? (boolean spreadsheet-id)})
               (assoc context :response (json-response 200 {:ok true}))))}))
