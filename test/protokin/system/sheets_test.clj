(ns protokin.system.sheets-test
  (:require
   [charred.api :as json]
   [clojure.test :refer [deftest is testing]]
   [hato.client :as hc]
   [protokin.system.sheets :as sheets]))

(deftest append-rows-request-test
  (let [req (atom nil)]
    (with-redefs [sheets/access-token (fn [_] "tok")
                  hc/request          (fn [r]
                                        (reset! req r)
                                        {:status 200 :body "{}"})]
      (testing "fills existing empty rows instead of inserting new ones"
        (sheets/append-rows! {:http-client :fake :credentials :fake}
                             "sid" "Transactions!A:K" [["a" 1]])
        (is (= :post (:method @req)))
        (is (= "https://sheets.googleapis.com/v4/spreadsheets/sid/values/Transactions%21A%3AK:append"
               (:url @req)))
        (is (= {"valueInputOption" "USER_ENTERED"
                "insertDataOption" "OVERWRITE"}
               (:query-params @req)))
        (is (= {:values [["a" 1]]}
               (json/read-json (:body @req) :key-fn keyword))))
      (testing "no request when there are no rows"
        (reset! req nil)
        (is (nil? (sheets/append-rows! {:http-client :fake :credentials :fake} "sid" "Raw_Log!A:E" [])))
        (is (nil? @req))))))

(deftest append-rows-checkbox-test
  (let [reqs (atom [])]
    (with-redefs [sheets/access-token (fn [_] "tok")
                  hc/request          (fn [r]
                                        (swap! reqs conj r)
                                        (cond
                                          (= :get (:method r))
                                          {:status 200
                                           :body   (json/write-json-str
                                                    {:sheets [{:properties {:title "Raw_Log" :sheetId 1}}
                                                              {:properties {:title "Transactions" :sheetId 77}}]})}

                                          (re-find #":append$" (:url r))
                                          {:status 200
                                           :body   (json/write-json-str
                                                    {:updates {:updatedRange "Transactions!A5:K8"}})}

                                          :else {:status 200 :body "{}"}))]
      (testing "checkboxes only on appended rows holding a boolean in the column"
        (sheets/append-rows! {:http-client :fake :credentials :fake}
                             "sid-cb" "Transactions!A:K"
                             [["a" 1 "" "" "" "" "" "" false]
                              ["b" 2 "" "" "" "" "" "" true]
                              ["c" 3 "" "" "" "" "" "" ""]
                              ["d" 4 "" "" "" "" "" "" false]]
                             {:checkbox-col "I"})
        (let [batch (last @reqs)]
          (is (= "https://sheets.googleapis.com/v4/spreadsheets/sid-cb:batchUpdate" (:url batch)))
          (is (= [{:setDataValidation
                   {:range {:sheetId 77 :startRowIndex 4 :endRowIndex 6
                            :startColumnIndex 8 :endColumnIndex 9}
                    :rule  {:condition {:type "BOOLEAN"} :strict true}}}
                  {:setDataValidation
                   {:range {:sheetId 77 :startRowIndex 7 :endRowIndex 8
                            :startColumnIndex 8 :endColumnIndex 9}
                    :rule  {:condition {:type "BOOLEAN"} :strict true}}}]
                 (:requests (json/read-json (:body batch) :key-fn keyword))))))
      (testing "the sheetId is cached, so a second append skips the metadata read"
        (reset! reqs [])
        (sheets/append-rows! {:http-client :fake :credentials :fake}
                             "sid-cb" "Transactions!A:K"
                             [["e" 5 "" "" "" "" "" "" true]]
                             {:checkbox-col "I"})
        (is (= [:post :post] (map :method @reqs))))
      (testing "no batchUpdate when no row has a boolean there"
        (reset! reqs [])
        (sheets/append-rows! {:http-client :fake :credentials :fake}
                             "sid-cb" "Transactions!A:K"
                             [["f" 6 "" "" "" "" "" "" ""]]
                             {:checkbox-col "I"})
        (is (= 1 (count @reqs)))))))

(deftest append-rows-checkbox-failure-test
  (with-redefs [sheets/access-token (fn [_] "tok")
                hc/request          (fn [r]
                                      (if (re-find #":append$" (:url r))
                                        {:status 200
                                         :body   (json/write-json-str
                                                  {:updates {:updatedRange "Registry!A3:F3"}})}
                                        {:status 500 :body "{}"}))]
    (testing "a failed checkbox step does not fail the append"
      (is (= "Registry!A3:F3"
             (get-in (sheets/append-rows! {:http-client :fake :credentials :fake}
                                          "sid-fail" "Registry!A:F"
                                          [["1" "u" "" "" "tg" false]]
                                          {:checkbox-col "F"})
                     [:updates :updatedRange]))))))

(deftest monthly-summary-from-transactions-test
  ;; Transactions!C2:I: Month, Entry_Type, Transaksi, Nominal, Category, Payment, Paid?
  (let [tx [["2027-01" "Actual" "Makan"            "45000"   "Food & Drink"  "Cash"   "TRUE"]
            ["2027-01" "Plan"   "Bulanan Keluarga" "2000000" "Family & Kids" "Debit"  "TRUE"]
            ["2027-01" "Plan"   "Listrik"          "500000"  "Utilities"     "Debit"  "FALSE"]
            ["2027-01" "Plan"   "Netflix"          "186000"  "Entertainment" "Credit" "FALSE"]
            ["2027-01" "Plan"   "Spotify"          "55000"   "Entertainment" "Credit" "TRUE"]
            ["2027-01" "Plan"   "Uang Jajan"       "500000"  "Food & Drink"  "Budget" ""]
            ["2027-01" "Plan"   "Uang Bensin"      "300000"  "Transport"     "Budget" "TRUE"]
            ["2026-12" "Actual" "Bensin"           "20000"   "Transport"     "Debit"  "TRUE"]]]
    (with-redefs [sheets/get-values (fn [_ _ range-a1 & _]
                                      (if (= "Transactions!C2:I" range-a1)
                                        tx
                                        (throw (ex-info "no CC tab" {}))))]
      (is (= {:month     "2027-01"
              :cash      45000
              :debit     2000000
              :credit    55000
              :unpaid-cc 186000}
             (sheets/read-monthly-summary :client "sid" "2027-01"))
          "ticked Plan bills count as spending; unticked bills and Budget rows do not"))))
