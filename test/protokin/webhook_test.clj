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
             :port 8080}
        reg {:sheets-client :fake-sheets
             :registry-sheet-id (:registry-sheet-id cfg)
             :cache (atom initial-cache)}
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
    (is (= {:status "ok"} (json/read-json (:body resp) :key-fn keyword)))))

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
  (let [{:keys [connector]} (make-test-connector {"42" {:spreadsheet-id "sheet-abc"}})]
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

(deftest webhook-start-and-connect-test
  (let [{:keys [connector registry]} (make-test-connector {})
        sent (atom [])
        reg-rows (atom [])]
    (with-redefs [telegram/send-message! (fn [_ chat-id text & _]
                                           (swap! sent conj {:chat-id chat-id :text text}))
                  sheets/verify-sheet! (fn [_ sid]
                                         {:ok true :title "My 2026 Budget" :sheets #{"Transactions"}})
                  sheets/get-values (fn [_ _ _] @reg-rows)
                  sheets/append-rows! (fn [_ _ _ rows]
                                        (swap! reg-rows into rows)
                                        {:updates {:updatedRows (count rows)}})]
      (testing "/start sends template URL and SA email"
        (let [resp (webhook-post connector "super-secret"
                                 {:update_id 2
                                  :message {:message_id 20
                                            :from {:id 42 :username "alice"}
                                            :chat {:id 42 :type "private"}
                                            :text "/start"}})]
          (is (= 200 (:status resp)))
          (is (= 1 (count @sent)))
          (is (str/includes? (:text (first @sent)) "template123"))
          (is (str/includes? (:text (first @sent)) "bot@test-project.iam.gserviceaccount.com"))))

      (testing "/connect verifies sheet and updates registry cache"
        (reset! sent [])
        (let [resp (webhook-post connector "super-secret"
                                 {:update_id 3
                                  :message {:message_id 21
                                            :from {:id 42 :username "alice"}
                                            :chat {:id 42 :type "private"}
                                            :text "/connect https://docs.google.com/spreadsheets/d/1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789/edit"}})]
          (is (= 200 (:status resp)))
          (is (= "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"
                 (registry/lookup-spreadsheet-id registry 42)))
          (is (str/includes? (:text (first @sent)) "My 2026 Budget")))))))

(deftest webhook-expense-undo-summary-test
  (let [{:keys [connector]} (make-test-connector {"42" {:spreadsheet-id "sheet-xyz"}})
        calls (atom [])
        sent (atom [])]
    (with-redefs [sheets/append-rows! (fn [_ sid range-a1 rows]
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
  (let [{:keys [connector]} (make-test-connector {"42" {:spreadsheet-id "sheet-xyz"}})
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
                  sheets/append-rows! (fn [_ _ range-a1 rows]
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
