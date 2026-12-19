(ns protokin.app.parser-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [protokin.app.parser :as parser])
  (:import
    (java.time LocalDate ZoneId)))

(deftest parse-command-test
  (testing "basic commands and bot mention stripping"
    (is (= {:command :start :raw-args nil :args []}
           (parser/parse-command "/start")))
    (is (= {:command :start :raw-args nil :args []}
           (parser/parse-command " /start@protokin_bot ")))
    (is (= {:command :connect
            :raw-args "https://docs.google.com/spreadsheets/d/1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789/edit#gid=0"
            :args ["https://docs.google.com/spreadsheets/d/1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789/edit#gid=0"]}
           (parser/parse-command "/connect https://docs.google.com/spreadsheets/d/1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789/edit#gid=0")))
    (is (= {:command :summary :raw-args "2026-12" :args ["2026-12"]}
           (parser/parse-command "/summary 2026-12")))
    (is (nil? (parser/parse-command "kopi 25k")))
    (is (nil? (parser/parse-command nil)))))

(deftest extract-spreadsheet-id-test
  (is (= "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"
         (parser/extract-spreadsheet-id "https://docs.google.com/spreadsheets/d/1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789/edit?usp=sharing")))
  (is (= "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"
         (parser/extract-spreadsheet-id "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789")))
  (is (nil? (parser/extract-spreadsheet-id "https://example.com/not-a-sheet")))
  (is (nil? (parser/extract-spreadsheet-id "short"))))

(deftest parse-amount-test
  (is (= 50000 (parser/parse-amount "50k")))
  (is (= 50000 (parser/parse-amount "50K")))
  (is (= 1500 (parser/parse-amount "1.5k")))
  (is (= 2500 (parser/parse-amount "2,5k")))
  (is (= 1500000 (parser/parse-amount "1.5jt")))
  (is (= 125000 (parser/parse-amount "125.000")))
  (is (= 125000 (parser/parse-amount "125,000")))
  (is (= 125000 (parser/parse-amount "125000")))
  (is (= 75000 (parser/parse-amount "Rp75.000")))
  (is (= 20000 (parser/parse-amount "rp20k")))
  (is (nil? (parser/parse-amount "0")))
  (is (nil? (parser/parse-amount "-500")))
  (is (nil? (parser/parse-amount "abc"))))

(deftest parse-expense-line-test
  (let [fixed-date (LocalDate/of 2026 12 13)]
    (testing "minimal line with smart defaults and keyword inference"
      (is (= {:ok {:date "2026-12-13"
                   :month "2026-12"
                   :entry-type "Actual"
                   :item "gopay"
                   :amount 50000
                   :category "Transport"
                   :payment "Debit"
                   :paid? true
                   :info ""}}
             (parser/parse-expense-line "gopay 50k" {:date fixed-date}))))

    (testing "multi-word item with explicit category, credit card, and default unpaid for Credit"
      (is (= {:ok {:date "2026-12-13"
                   :month "2026-12"
                   :entry-type "Actual"
                   :item "kopi susu gula aren"
                   :amount 28000
                   :category "Food & Drink"
                   :payment "Credit"
                   :paid? false
                   :info ""}}
             (parser/parse-expense-line "kopi susu gula aren 28k food cc" {:date fixed-date}))))

    (testing "item containing numbers before the amount token"
      (is (= {:ok {:date "2026-12-13"
                   :month "2026-12"
                   :entry-type "Actual"
                   :item "iPhone 15 case"
                   :amount 125000
                   :category "Shopping"
                   :payment "Cash"
                   :paid? true
                   :info ""}}
             (parser/parse-expense-line "iPhone 15 case 125.000 shopping cash paid" {:date fixed-date}))))

    (testing "explicit paid override on credit card"
      (is (= {:ok {:date "2026-12-13"
                   :month "2026-12"
                   :entry-type "Actual"
                   :item "by.u paket"
                   :amount 100000
                   :category "Utilities"
                   :payment "Credit"
                   :paid? true
                   :info ""}}
             (parser/parse-expense-line "by.u paket 100k cc paid" {:date fixed-date}))))

    (testing "unknown item defaults to Other"
      (is (= "Other"
             (get-in (parser/parse-expense-line "widget misterius 15k" {:date fixed-date})
                     [:ok :category]))))

    (testing "invalid lines return structured error"
      (is (contains? (parser/parse-expense-line "just text without amount" {:date fixed-date})
                     :error))
      (is (contains? (parser/parse-expense-line "50k" {:date fixed-date})
                     :error)))))

(deftest parse-expenses-multiline-test
  (let [fixed-date (LocalDate/of 2026 12 13)
        msg (str "pentol 15k\n"
                 "\n"
                 "grab ke kantor 45.000 transport cash\n"
                 "invalid line here\n"
                 "netflix 186000 ent cc")
        {:keys [entries errors]} (parser/parse-expenses msg {:date fixed-date
                                                            :zone (ZoneId/of "Asia/Jakarta")})]
    (is (= 3 (count entries)))
    (is (= 1 (count errors)))
    (is (= ["pentol" "grab ke kantor" "netflix"] (mapv :item entries)))
    (is (= ["Food & Drink" "Transport" "Entertainment"] (mapv :category entries)))
    (is (= ["Debit" "Cash" "Credit"] (mapv :payment entries)))
    (is (= [true true false] (mapv :paid? entries)))))
