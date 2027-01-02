(ns protokin.webhook-test
  (:require
    [charred.api :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [io.pedestal.connector.test :as test]
    [protokin.app.registry :as registry]
    [protokin.system.server :as server]
    [protokin.system.sheets :as sheets]
    [protokin.system.telegram :as telegram]))

(defn- make-test-connector
  [initial-cache]
  (let [cfg {:bot-token "test-bot-token"
             :webhook-secret "super-secret"
             :registry-sheet-id "reg-sheet-123"
             :sa-client-email "bot@test-project.iam.gserviceaccount.com"
             :template-sheet-url "https://docs.google.com/spreadsheets/d/template123/edit"
             :timezone "Asia/Jakarta"
             :admin-chat-id "999"
             :port 8080}
        reg {:sheets-client :fake-sheets
             :registry-sheet-id (:registry-sheet-id cfg)
             :cache (atom (registry/cache-state initial-cache))}
        deps {:config cfg
              :sheets :fake-sheets
              :registry reg
              :telegram :fake-tg}]
    {:connector (server/make-connector deps)
     :registry reg}))

(defn- webhook-post
  [connector secret payload]
  (test/response-for connector :post "/webhook"
                     :headers (cond-> {"Content-Type" "application/json"}
                                secret (assoc "X-Telegram-Bot-Api-Secret-Token" secret))
                     :body (json/write-json-str payload)))

(deftest health-endpoint-test
  (let [{:keys [connector]} (make-test-connector {})
        resp (test/response-for connector :get "/health")]
    (is (= 200 (:status resp)))
    (is (= {:status "ok" :version "dev"} (json/read-json (:body resp) :key-fn keyword)))))

(deftest health-endpoint-version-test
  (let [connector (server/make-connector {:config {:port 8080 :app-version "v1.4.0" :app-commit "abc1234"}})
        resp      (test/response-for connector :get "/health")]
    (is (= {:status "ok" :version "v1.4.0" :commit "abc1234"}
           (json/read-json (:body resp) :key-fn keyword)))))

(deftest webhook-secret-verification-test
  (let [{:keys [connector]} (make-test-connector {})
        payload {:update_id 1
                 :message {:message_id 10
                           :from {:id 42 :username "alice"}
                           :chat {:id 42 :type "private"}
                           :text "/start"}}]
    (testing "missing secret returns 401"
      (is (= 401 (:status (webhook-post connector nil payload)))))
    (testing "wrong secret returns 401"
      (is (= 401 (:status (webhook-post connector "wrong" payload)))))))

(deftest webhook-error-boundary-test
  (let [{:keys [connector]} (make-test-connector {"42" {:spreadsheet-id "sheet-abc" :approved? true}})]
    (with-redefs [sheets/append-rows! (fn [& _] (throw (RuntimeException. "boom")))]
      (let [resp (webhook-post connector "super-secret"
                               {:update_id 99
                                :message {:message_id 11
                                          :from {:id 42 :username "alice"}
                                          :chat {:id 42 :type "private"}
                                          :text "kopi 25k"}})]
        (is (= 200 (:status resp)))
        (is (= {:ok true :handled false}
               (json/read-json (:body resp) :key-fn keyword)))))))

(defn- tg-message
  [update-id message-id text]
  {:update_id update-id
   :message {:message_id message-id
             :from {:id 42 :username "alice" :first_name "Alice"}
             :chat {:id 42 :type "private"}
             :text text}})

(defn- expire-cache!
  "Simulate the cache TTL passing, so the next lookup re-reads the Registry Sheet."
  [registry]
  (swap! (:cache registry) assoc :loaded-at 0))

(deftest webhook-approval-gate-test
  (let [{:keys [connector registry]} (make-test-connector {})
        sent      (atom [])
        reg-rows  (atom [])
        appends   (atom [])
        updates   (atom [])
        verified  (atom [])
        post!     (fn [update-id text]
                    (reset! sent [])
                    (webhook-post connector "super-secret" (tg-message update-id (+ 100 update-id) text)))
        to-user   (fn [] (filterv #(= 42 (:chat-id %)) @sent))
        to-admin  (fn [] (filterv #(= "999" (:chat-id %)) @sent))
        set-tick! (fn [v]
                    (swap! reg-rows (fn [rows] (mapv #(assoc % 5 v) rows)))
                    (expire-cache! registry))]
    (with-redefs [telegram/send-message! (fn [_ chat-id text & _]
                                           (swap! sent conj {:chat-id chat-id :text text}))
                  sheets/verify-sheet! (fn [_ sid]
                                         (swap! verified conj sid)
                                         {:ok true :title "My 2026 Budget" :sheets #{"Transactions"}})
                  sheets/get-values (fn [_ _ _ & _] @reg-rows)
                  sheets/append-rows! (fn [_ _ range-a1 rows & _]
                                        (swap! appends conj {:range range-a1 :rows rows})
                                        (when (= "Registry!A:F" range-a1)
                                          (swap! reg-rows into rows))
                                        {:updates {:updatedRows (count rows)}})
                  sheets/update-values! (fn [_ _ range-a1 rows]
                                          (swap! updates conj {:range range-a1 :rows rows}))]
      (testing "unknown user sending an expense is told to /start, nothing is written"
        (is (= 200 (:status (post! 1 "kopi 25k"))))
        (is (empty? @appends))
        (is (str/includes? (:text (first (to-user))) "Send /start first")))

      (testing "/start from an unknown user adds a pending row and alerts the admin"
        (is (= 200 (:status (post! 2 "/start"))))
        (is (= [{:range "Registry!A:F" :rows [["42" "alice" "" "" "tg" false]]}] @appends))
        (let [reply (:text (first (to-user)))]
          (is (str/includes? reply "Access requested"))
          (is (str/includes? reply "<code>42</code>"))
          (is (not (str/includes? reply "template123")) "no setup instructions before approval")
          (is (not (str/includes? reply "bot@test-project")) "SA email stays hidden"))
        (let [alert (:text (first (to-admin)))]
          (is (str/includes? alert "New user waiting for approval"))
          (is (str/includes? alert "Alice (@alice)"))
          (is (str/includes? alert "<code>42</code>"))))

      (testing "/start again adds no row and sends no second alert"
        (reset! appends [])
        (post! 3 "/start")
        (is (empty? @appends))
        (is (empty? (to-admin)))
        (is (str/includes? (:text (first (to-user))) "Still waiting for approval")))

      (testing "a pending user cannot /connect or log expenses"
        (reset! appends [])
        (post! 4 "/connect https://docs.google.com/spreadsheets/d/1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789/edit")
        (is (empty? @verified) "the bot never calls Google Sheets for a pending user")
        (is (str/includes? (:text (first (to-user))) "Still waiting for approval"))
        (post! 5 "kopi 25k")
        (is (empty? @appends))
        (is (str/includes? (:text (first (to-user))) "Still waiting for approval")))

      (testing "after the owner ticks approved?, /start shows setup instructions"
        (set-tick! "TRUE")
        (post! 6 "/start")
        (let [reply (:text (first (to-user)))]
          (is (str/includes? reply "template123"))
          (is (str/includes? reply "bot@test-project.iam.gserviceaccount.com"))))

      (testing "/connect writes only columns B-D, never provider or approved?"
        (post! 7 "/connect https://docs.google.com/spreadsheets/d/1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789/edit")
        (is (= ["1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"] @verified))
        (is (= "Registry!B2:D2" (:range (first @updates))))
        (is (= ["alice" "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"]
               (subvec (first (:rows (first @updates))) 0 2)))
        (is (= "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"
               (registry/lookup-spreadsheet-id registry 42)))
        (is (str/includes? (:text (first (to-user))) "My 2026 Budget")))

      (testing "unticking approved? blocks the user once the cache expires"
        (swap! reg-rows (fn [rows] (mapv #(assoc % 2 "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789") rows)))
        (set-tick! "FALSE")
        (reset! appends [])
        (post! 8 "kopi 25k")
        (is (empty? @appends))
        (is (str/includes? (:text (first (to-user))) "Still waiting for approval"))))))

(deftest webhook-admin-alert-failure-test
  (let [{:keys [connector]} (make-test-connector {})
        sent     (atom [])
        reg-rows (atom [])]
    (with-redefs [telegram/send-message! (fn [_ chat-id text & _]
                                           (when (= "999" chat-id)
                                             (throw (RuntimeException. "telegram down")))
                                           (swap! sent conj {:chat-id chat-id :text text}))
                  sheets/get-values (fn [_ _ _ & _] @reg-rows)
                  sheets/append-rows! (fn [_ _ _ rows & _] (swap! reg-rows into rows))]
      (testing "a failed admin alert still answers the user"
        (let [resp (webhook-post connector "super-secret" (tg-message 1 101 "/start"))]
          (is (= 200 (:status resp)))
          (is (= {:ok true} (json/read-json (:body resp) :key-fn keyword)))
          (is (str/includes? (:text (first @sent)) "Access requested")))))))

(deftest webhook-expense-undo-summary-test
  (let [{:keys [connector]} (make-test-connector {"42" {:spreadsheet-id "sheet-xyz" :approved? true}})
        calls (atom [])
        sent (atom [])]
    (with-redefs [sheets/append-rows! (fn [_ sid range-a1 rows & _]
                                        (swap! calls conj {:op :append :sid sid :range range-a1 :rows rows}))
                  sheets/unpaid-cc-total (fn [_ _] 186000)
                  sheets/delete-by-msg-id! (fn [_ sid _]
                                             (swap! calls conj {:op :delete :sid sid})
                                             {:deleted 2 :msg-id "30"})
                  sheets/read-monthly-summary (fn [_ _ month]
                                                {:month month :cash 45000 :debit 25000 :credit 186000 :unpaid-cc 186000})
                  telegram/send-message! (fn [_ chat-id text & _]
                                           (swap! sent conj {:chat-id chat-id :text text}))]
      (testing "multi-line expenses append Raw_Log before Transactions and reply with receipt"
        (let [resp (webhook-post connector "super-secret"
                                 {:update_id 4
                                  :message {:message_id 30
                                            :from {:id 42 :username "alice"}
                                            :chat {:id 42 :type "private"}
                                            :text "kopi 25k\nnetflix 186k ent cc"}})]
          (is (= 200 (:status resp)))
          (is (= ["Raw_Log!A:E" "Transactions!A:K"] (mapv :range @calls)))
          (is (= 2 (count (:rows (second @calls)))))
          (is (= "OK" (get-in @calls [0 :rows 0 4])))
          (is (str/includes? (:text (first @sent)) "Recorded 2 expenses"))
          (is (str/includes? (:text (first @sent)) "186.000"))))

      (testing "/undo deletes last message rows"
        (reset! sent [])
        (let [resp (webhook-post connector "super-secret"
                                 {:update_id 5
                                  :message {:message_id 31
                                            :from {:id 42 :username "alice"}
                                            :chat {:id 42 :type "private"}
                                            :text "/undo"}})]
          (is (= 200 (:status resp)))
          (is (str/includes? (:text (first @sent)) "Undid <b>2</b> rows"))))

      (testing "/summary replies with monthly breakdown"
        (reset! sent [])
        (let [resp (webhook-post connector "super-secret"
                                 {:update_id 6
                                  :message {:message_id 32
                                            :from {:id 42 :username "alice"}
                                            :chat {:id 42 :type "private"}
                                            :text "/summary 2026-12"}})]
          (is (= 200 (:status resp)))
          (is (str/includes? (:text (first @sent)) "Summary for 2026-12"))
          (is (str/includes? (:text (first @sent)) "186.000")))))))

(deftest webhook-importrab-test
  (let [{:keys [connector]} (make-test-connector {"42" {:spreadsheet-id "sheet-xyz" :approved? true}})
        appended (atom [])
        sent (atom [])
        tx-rows (atom [])
        reads (atom [])
        importrab (fn [update-id text]
                    (reset! sent [])
                    (webhook-post connector "super-secret"
                                  {:update_id update-id
                                   :message {:message_id 40
                                             :from {:id 42 :username "alice"}
                                             :chat {:id 42 :type "private"}
                                             :text text}}))]
    (with-redefs [sheets/get-values (fn [_ _ range-a1 & [opts]]
                                      (swap! reads conj {:range range-a1 :opts opts})
                                      (case range-a1
                                        "RAB_Templates!A2:F" [[true "Listrik" 500000 "Utilities" "Debit"]
                                                              [false "Gym" 300000 "Sports & Fitness" "Credit"]
                                                              [true "Netflix" 186000 "Entertainment" "Credit"]]
                                        "Transactions!C2:E" @tx-rows))
                  sheets/append-rows! (fn [_ _ range-a1 rows & _]
                                        (swap! appended conj {:range range-a1 :rows rows}))
                  telegram/send-message! (fn [_ _ text & _] (swap! sent conj text))]
      (testing "imports active templates as Plan rows for the given month"
        (is (= 200 (:status (importrab 7 "/importrab 2027-01"))))
        (is (= {:unformatted? true} (:opts (first @reads))))
        (is (= ["Raw_Log!A:E" "Transactions!A:K"] (mapv :range @appended)))
        (is (= ["42" "40" "/importrab 2027-01" "RAB"]
               (subvec (first (:rows (first @appended))) 1)))
        (let [{:keys [range rows]} (second @appended)]
          (is (= "Transactions!A:K" range))
          (is (= [["2027-01-01" "'2027-01" "Plan" "Listrik" 500000 "Utilities" "Debit" false "" "40"]
                  ["2027-01-01" "'2027-01" "Plan" "Netflix" 186000 "Entertainment" "Credit" false "" "40"]]
                 (mapv #(subvec % 1) rows))))
        (is (str/includes? (first @sent) "Imported 2 plan items for 2027-01"))
        (is (str/includes? (first @sent) "686.000")))

      (testing "skips items already planned for that month"
        (reset! appended [])
        (reset! tx-rows [["2027-01" "Plan" "Listrik"]])
        (importrab 8 "/importrab 2027-01")
        (is (= ["Netflix"] (mapv #(nth % 4) (:rows (second @appended)))))
        (is (str/includes? (first @sent) "Skipped 1 item already planned")))

      (testing "does nothing when everything is already imported"
        (reset! appended [])
        (reset! tx-rows [["2027-01" "Plan" "Listrik"] ["2027-01" "Plan" "Netflix"]])
        (importrab 9 "/importrab 2027-01")
        (is (empty? @appended))
        (is (str/includes? (first @sent) "already imported")))

      (testing "rejects an invalid month"
        (reset! appended [])
        (importrab 10 "/importrab januari")
        (is (empty? @appended))
        (is (str/includes? (first @sent) "Invalid month format"))))))
