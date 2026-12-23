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
