(ns protokin.app.rab
  "Pure logic for /importrab: turn RAB_Templates rows into Plan rows for Transactions."
  (:require
   [clojure.string :as str]))

(def templates-range
  "RAB_Templates columns: A Active, B Transaksi, C Nominal, D Category, E Payment, F Info."
  "RAB_Templates!A2:F")

(defn- active?
  [v]
  (cond
    (boolean? v) v
    (string? v)  (= "TRUE" (str/upper-case (str/trim v)))
    :else        false))

(defn- ->amount
  "Nominal is read unformatted, so it is normally a number already."
  [v]
  (cond
    (number? v) (long (Math/round (double v)))
    (string? v) (let [digits (str/replace v #"[^\d]" "")]
                  (if (seq digits) (parse-long digits) 0))
    :else       0))

(defn- ->text
  [v]
  (some-> v str str/trim not-empty))

(defn active-templates
  "Rows of RAB_Templates (header excluded) that are Active and have a Transaksi."
  [rows]
  (->> rows
       (filter #(active? (nth % 0 nil)))
       (keep (fn [row]
               (when-let [item (->text (nth row 1 nil))]
                 {:item     item
                  :amount   (->amount (nth row 2 nil))
                  :category (or (->text (nth row 3 nil)) "Other")
                  :payment  (or (->text (nth row 4 nil)) "Debit")
                  :info     (or (->text (nth row 5 nil)) "")})))
       vec))

(defn budget?
  "A Budget row is a spending allowance (e.g. Uang Jajan), not a bill: it is settled by
   many Actual rows, so Paid? does not apply to it."
  [payment]
  (= "Budget" payment))

(defn plan-rows
  "Transactions rows (A:K) for the given templates, dated the 1st of month (YYYY-MM).
   Paid? is FALSE for bills and blank for Budget rows."
  [templates {:keys [ts month msg-id]}]
  (mapv (fn [{:keys [item amount category payment info]}]
          [ts
           (str month "-01")
           (str "'" month)
           "Plan"
           item
           amount
           category
           payment
           (if (budget? payment) "" false)
           info
           (str msg-id)])
        templates))

(defn existing-plan-items
  "Transaksi values of Plan rows already in Transactions for month.
   tx-rows are Transactions!C2:E rows: C Month, D Entry_Type, E Transaksi."
  [tx-rows month]
  (->> tx-rows
       (filter (fn [row]
                 (and (= month (->text (nth row 0 nil)))
                      (= "Plan" (->text (nth row 1 nil))))))
       (keep #(->text (nth % 2 nil)))
       set))

(defn split-new
  "Split templates into those not yet planned for the month and those already there."
  [templates existing-items]
  (let [{already true fresh false} (group-by #(contains? existing-items (:item %)) templates)]
    {:new     (vec fresh)
     :already (vec already)}))
