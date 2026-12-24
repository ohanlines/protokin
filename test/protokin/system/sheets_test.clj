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
