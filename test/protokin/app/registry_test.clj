(ns protokin.app.registry-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [protokin.app.registry :as registry]
    [protokin.system.sheets :as sheets]))

(deftest registry-rows-test
  (let [rows  (atom [["1" "owner" "sheet-1" "2026-12-01" "tg" "TRUE"]
                     ["2" "friend" "" "" "tg" "FALSE"]
                     ["3" "legacy" "sheet-3" "2026-11-01"]
                     ["+62812" "" "sheet-4" "" "im" "TRUE"]
                     ["" "no-id" "sheet-5" "" "tg" "TRUE"]])
        reads (atom 0)
        reg   (registry/make-registry :fake-sheets "reg")]
    (with-redefs [sheets/get-values (fn [& _] (swap! reads inc) @rows)]
      (let [users (registry/refresh-cache! reg)]
        (testing "approved rows with a sheet"
          (is (= {:spreadsheet-id "sheet-1" :approved? true}
                 (select-keys (users "1") [:spreadsheet-id :approved?]))))
        (testing "pending rows without a sheet are kept"
          (is (= {:spreadsheet-id nil :approved? false :row-number 3}
                 (select-keys (users "2") [:spreadsheet-id :approved? :row-number]))))
        (testing "rows from before the approved? column are blocked (blank = not approved)"
          (is (false? (:approved? (users "3")))))
        (testing "other providers and rows without a user ID are skipped"
          (is (= #{"1" "2" "3"} (set (keys users)))))))))

(deftest registry-cache-ttl-test
  (let [rows  (atom [["1" "owner" "sheet-1" "" "tg" "TRUE"]])
        reads (atom 0)
        reg   (registry/make-registry :fake-sheets "reg")]
    (with-redefs [sheets/get-values (fn [& _] (swap! reads inc) @rows)]
      (testing "first lookup reads the sheet, the next one uses the cache"
        (is (true? (:approved? (registry/lookup-user reg 1))))
        (is (true? (:approved? (registry/lookup-user reg 1))))
        (is (= 1 @reads)))
      (testing "an unticked row is picked up once the cache expires"
        (reset! rows [["1" "owner" "sheet-1" "" "tg" "FALSE"]])
        (is (true? (:approved? (registry/lookup-user reg 1))) "still cached")
        (swap! (:cache reg) assoc :loaded-at 0)
        (is (false? (:approved? (registry/lookup-user reg 1))))
        (is (= 2 @reads)))
      (testing "an unknown user always re-reads the sheet"
        (is (nil? (registry/lookup-user reg 7)))
        (is (= 3 @reads))))))

(deftest ensure-pending-user-test
  (let [rows    (atom [["1" "owner" "sheet-1" "" "tg" "TRUE"]])
        appends (atom [])
        reg     (registry/make-registry :fake-sheets "reg")]
    (with-redefs [sheets/get-values (fn [& _] @rows)
                  sheets/append-rows! (fn [_ _ range-a1 new-rows & _]
                                        (swap! appends conj [range-a1 new-rows])
                                        (swap! rows into new-rows))]
      (testing "an existing row is never touched, even an approved one"
        (is (= {:created? false} (select-keys (registry/ensure-pending-user! reg {:telegram-user-id 1}) [:created?])))
        (is (empty? @appends)))
      (testing "a new user gets one unticked row"
        (is (:created? (registry/ensure-pending-user! reg {:telegram-user-id 2 :username "bob"})))
        (is (= [["Registry!A:F" [["2" "bob" "" "" "tg" false]]]] @appends))
        (is (false? (:approved? (registry/lookup-user reg 2)))))
      (testing "a second /start does not add another row"
        (is (false? (:created? (registry/ensure-pending-user! reg {:telegram-user-id 2 :username "bob"}))))
        (is (= 1 (count @appends)))))))
