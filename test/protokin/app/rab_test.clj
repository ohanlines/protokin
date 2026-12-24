(ns protokin.app.rab-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [protokin.app.rab :as rab]))

(def template-rows
  [[true "Listrik" 500000 "Utilities" "Debit" "PLN"]
   [false "Gym" 300000 "Sports & Fitness" "Credit"]
   [true "" 100000 "Other" "Cash"]
   ["TRUE" "Netflix" "186.000" "Entertainment" "Credit"]
   [true "Arisan" 250000.0]
   []])

(deftest active-templates-test
  (testing "keeps Active rows with a Transaksi and fills defaults"
    (is (= [{:item "Listrik" :amount 500000 :category "Utilities" :payment "Debit" :info "PLN"}
            {:item "Netflix" :amount 186000 :category "Entertainment" :payment "Credit" :info ""}
            {:item "Arisan" :amount 250000 :category "Other" :payment "Debit" :info ""}]
           (rab/active-templates template-rows))))
  (testing "empty sheet"
    (is (= [] (rab/active-templates [])))))

(deftest plan-rows-test
  (is (= [["2026-12-23T10:00:00+07:00" "2027-01-01" "'2027-01" "Plan"
           "Listrik" 500000 "Utilities" "Debit" false "PLN" "77"]]
         (rab/plan-rows [{:item "Listrik" :amount 500000 :category "Utilities" :payment "Debit" :info "PLN"}]
                        {:ts "2026-12-23T10:00:00+07:00" :month "2027-01" :msg-id 77})))
  (testing "Budget rows leave Paid? blank"
    (is (= [["ts" "2027-01-01" "'2027-01" "Plan"
             "Uang Jajan" 500000 "Food & Drink" "Budget" "" "" "77"]]
           (rab/plan-rows [{:item "Uang Jajan" :amount 500000 :category "Food & Drink" :payment "Budget" :info ""}]
                          {:ts "ts" :month "2027-01" :msg-id 77})))))

(deftest existing-plan-items-test
  (let [tx-rows [["2027-01" "Plan" "Listrik"]
                 ["2027-01" "Actual" "Netflix"]
                 ["2026-12" "Plan" "Arisan"]
                 ["2027-01" "Plan" " Arisan "]
                 ["2027-01"]]]
    (is (= #{"Listrik" "Arisan"} (rab/existing-plan-items tx-rows "2027-01")))))

(deftest split-new-test
  (let [templates (rab/active-templates template-rows)
        {fresh :new already :already} (rab/split-new templates #{"Listrik"})]
    (is (= ["Netflix" "Arisan"] (mapv :item fresh)))
    (is (= ["Listrik"] (mapv :item already)))))
