(ns protokin.system.telegram
  (:require
   [charred.api :as json]
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [hato.client :as hc])
  (:import
   (java.text NumberFormat)
   (java.util Locale)))

(defn make-client
  [http-client bot-token]
  {:http-client http-client
   :bot-token bot-token})

(defn html-escape
  [s]
  (-> (str (or s ""))
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn format-idr
  [amount]
  (let [nf (NumberFormat/getIntegerInstance (Locale/forLanguageTag "id-ID"))]
    (str "Rp" (.format nf (long (or amount 0))))))

(defn send-message!
  "Send a Telegram message via Bot API sendMessage."
  [{:keys [http-client bot-token]} chat-id text & [{:keys [parse-mode]
                                                    :or   {parse-mode "HTML"}}]]
  (when (and chat-id (seq text))
    (let [payload (cond-> {:chat_id chat-id
                           :text text}
                    parse-mode (assoc :parse_mode parse-mode))
          resp    (hc/post (str "https://api.telegram.org/bot" bot-token "/sendMessage")
                           {:http-client       http-client
                            :headers           {"Content-Type" "application/json"}
                            :body              (json/write-json-str payload)
                            :timeout           10000
                            :throw-exceptions? false})]
      (when-not (<= 200 (:status resp) 299)
        (log/warn "Telegram sendMessage failed"
                  {:status  (:status resp)
                   :chat-id chat-id
                   :body    (:body resp)}))
      resp)))

(defn format-receipt
  "Format recorded expense entries, parse errors, and unpaid CC balance as an HTML Telegram receipt."
  [entries errors unpaid-cc]
  (let [rows-text (->> entries
                       (map (fn [{:keys [item amount category payment paid?]}]
                              (str "• <b>" (html-escape item) "</b> — " (format-idr amount)
                                   "\n  " (html-escape category) " · " payment
                                   (when-not paid? " (unpaid)"))))
                       (str/join "\n"))
        total     (reduce + 0 (map :amount entries))
        header    (when (seq entries)
                    (str "✅ <b>Recorded " (count entries)
                         (if (= 1 (count entries)) " expense" " expenses")
                         "</b> (" (format-idr total) ")\n\n"
                         rows-text
                         "\n\n💳 <b>Unpaid CC Bill:</b> " (format-idr unpaid-cc)))
        err-text  (when (seq errors)
                    (str "⚠️ <b>Could not parse " (count errors)
                         (if (= 1 (count errors)) " line" " lines")
                         ":</b>\n"
                         (->> errors
                              (map #(str "• <code>" (html-escape (:line %)) "</code>"))
                              (str/join "\n"))
                         "\n\nFormat: <code>&lt;item&gt; &lt;amount&gt; [category] [cash|debit|cc] [paid|unpaid]</code>"))]
    (->> [header err-text]
         (remove nil?)
         (str/join "\n\n"))))

(defn format-summary
  "Format monthly Cash/Debit/Credit summary and unpaid CC balance."
  [{:keys [month cash debit credit unpaid-cc]}]
  (let [total (+ cash debit credit)]
    (str "📊 <b>Summary for " (html-escape month) "</b>\n\n"
         "• Cash: <b>" (format-idr cash) "</b>\n"
         "• Debit: <b>" (format-idr debit) "</b>\n"
         "• Credit: <b>" (format-idr credit) "</b>\n"
         "• Total: <b>" (format-idr total) "</b>\n\n"
         "💳 Unpaid CC Bill: <b>" (format-idr unpaid-cc) "</b>")))

(defn get-me
  "Call Bot API getMe. Returns the bot user map, or throws ex-info when the token is rejected."
  [{:keys [http-client bot-token]}]
  (let [resp (hc/get (str "https://api.telegram.org/bot" bot-token "/getMe")
                     {:http-client       http-client
                      :timeout           10000
                      :throw-exceptions? false})
        body (try
               (json/read-json (:body resp) :key-fn keyword)
               (catch Exception _ nil))]
    (if (and (<= 200 (:status resp) 299) (:ok body))
      (:result body)
      (throw (ex-info (str "Telegram getMe failed: HTTP " (:status resp))
                      {:status      (:status resp)
                       :description (:description body)})))))

(defn startup-check-message
  "Describe why the getMe startup check failed: a rejected token (401/404),
  another HTTP error from Telegram, or no response at all (network)."
  [e]
  (let [{:keys [status description]} (ex-data e)]
    (cond
      (#{401 404} status)
      "Telegram: bot token rejected (check BOT_TOKEN)"

      status
      (str "Telegram: getMe failed with HTTP " status
           (when description (str " (" description ")")))

      :else
      (str "Telegram: cannot reach api.telegram.org (check network/IPv4/proxy): "
           (or (ex-message e) (.getName (class e)))))))

;; ---------------------------------------------------------------------------
;; Component

(defrecord TelegramClient [config http http-client bot-token]
  ;; `http-client` and `bot-token` are the keys send-message! destructures.
  component/Lifecycle
  (start [this]
    (if http-client
      this
      (let [this' (assoc this
                         :http-client (:client http)
                         :bot-token (:bot-token config))]
        (when (:startup-checks? config)
          (let [bot (try
                      (get-me this')
                      (catch Exception e
                        (throw (ex-info (startup-check-message e)
                                        {:component :telegram} e))))]
            (log/info "Telegram: bot token OK" {:username (:username bot)})))
        this')))
  (stop [this]
    (assoc this :http-client nil :bot-token nil)))

(defn new-telegram-client
  []
  (component/using (map->TelegramClient {})
                   {:config :config
                    :http   :http-client}))
