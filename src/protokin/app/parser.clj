(ns protokin.app.parser
  (:require
   [clojure.string :as str])
  (:import
   (java.time LocalDate ZoneId)
   (java.time.format DateTimeFormatter)))

(def canonical-categories
  "Canonical 19 categories preserved from protokin.utils.variables."
  {"food"          "Food & Drink"
   "groceries"     "Groceries"
   "transport"     "Transport"
   "travel"        "Travel"
   "shopping"      "Shopping"
   "bills"         "Bills"
   "utilities"     "Utilities"
   "health"        "Health"
   "beauty"        "Personal Care"
   "entertainment" "Entertainment"
   "hobbies"       "Toys & Hobbies"
   "sport"         "Sports & Fitness"
   "gifts"         "Gift & Donations"
   "family"        "Family & Kids"
   "education"     "Education"
   "savings"       "Savings & Investments"
   "tools"         "Tools & Software"
   "work"          "Work Expenses"
   "other"         "Other"})

(def category-aliases
  "Explicit token aliases -> canonical category label."
  (merge
   canonical-categories
   {"fnb"      "Food & Drink"
    "drink"    "Food & Drink"
    "snack"    "Food & Drink"
    "makan"    "Food & Drink"
    "kopi"     "Food & Drink"
    "grocery"  "Groceries"
    "mart"     "Groceries"
    "belanja"  "Groceries"
    "trans"    "Transport"
    "ojek"     "Transport"
    "commute"  "Transport"
    "trip"     "Travel"
    "hotel"    "Travel"
    "flight"   "Travel"
    "shop"     "Shopping"
    "bill"     "Bills"
    "tagihan"  "Bills"
    "util"     "Utilities"
    "internet" "Utilities"
    "mobile"   "Utilities"
    "data"     "Utilities"
    "listrik"  "Utilities"
    "med"      "Health"
    "medical"  "Health"
    "obat"     "Health"
    "care"     "Personal Care"
    "skincare" "Personal Care"
    "ent"      "Entertainment"
    "movie"    "Entertainment"
    "game"     "Entertainment"
    "hobby"    "Toys & Hobbies"
    "toys"     "Toys & Hobbies"
    "gym"      "Sports & Fitness"
    "fitness"  "Sports & Fitness"
    "gift"     "Gift & Donations"
    "donasi"   "Gift & Donations"
    "charity"  "Gift & Donations"
    "kids"     "Family & Kids"
    "edu"      "Education"
    "book"     "Education"
    "course"   "Education"
    "invest"   "Savings & Investments"
    "saving"   "Savings & Investments"
    "tabungan" "Savings & Investments"
    "tool"     "Tools & Software"
    "software" "Tools & Software"
    "saas"     "Tools & Software"
    "office"   "Work Expenses"
    "others"   "Other"}))

(def item-keyword->category
  "Substring/keyword inference from item description when no category alias is given."
  {"gopay"        "Transport"
   "grab"         "Transport"
   "gojek"        "Transport"
   "mrt"          "Transport"
   "krl"          "Transport"
   "lrt"          "Transport"
   "transjakarta" "Transport"
   "bensin"       "Transport"
   "pertamina"    "Transport"
   "parkir"       "Transport"
   "tol"          "Transport"
   "by.u"         "Utilities"
   "byu"          "Utilities"
   "telkomsel"    "Utilities"
   "indosat"      "Utilities"
   "xl"           "Utilities"
   "pulsa"        "Utilities"
   "wifi"         "Utilities"
   "pln"          "Utilities"
   "listrik"      "Utilities"
   "pdam"         "Utilities"
   "pentol"       "Food & Drink"
   "thaigreen"    "Food & Drink"
   "kopi"         "Food & Drink"
   "coffee"       "Food & Drink"
   "nasi"         "Food & Drink"
   "bakso"        "Food & Drink"
   "mie"          "Food & Drink"
   "lunch"        "Food & Drink"
   "dinner"       "Food & Drink"
   "breakfast"    "Food & Drink"
   "snack"        "Food & Drink"
   "alfamart"     "Groceries"
   "indomaret"    "Groceries"
   "superindo"    "Groceries"
   "apotek"       "Health"
   "obat"         "Health"
   "dokter"       "Health"
   "netflix"      "Entertainment"
   "spotify"      "Entertainment"
   "bioskop"      "Entertainment"})

(def payment-aliases
  {"cash"     "Cash"
   "tunai"    "Cash"
   "debit"    "Debit"
   "qris"     "Debit"
   "tf"       "Debit"
   "transfer" "Debit"
   "bca"      "Debit"
   "mandiri"  "Debit"
   "cc"       "Credit"
   "credit"   "Credit"
   "kredit"   "Credit"})

(def paid-aliases
  {"paid"   true
   "lunas"  true
   "sudah"  true
   "done"   true
   "unpaid" false
   "belum"  false
   "hutang" false})

(defn categories-help-text
  []
  (->> canonical-categories
       (sort-by key)
       (map (fn [[k v]] (str "• `" k "` — " v)))
       (str/join "\n")))

(defn extract-spreadsheet-id
  "Extract Google Spreadsheet ID from a URL or bare ID string."
  [input]
  (when-let [s (some-> input str/trim not-empty)]
    (or (second (re-find #"/spreadsheets/d/([a-zA-Z0-9_-]+)" s))
        (re-matches #"[a-zA-Z0-9_-]{20,}" s))))

(defn parse-command
  "Parse a Telegram command message into {:command kw :args [...] :raw-args str} or nil."
  [text]
  (let [trimmed (some-> text str/trim)]
    (when (and trimmed (str/starts-with? trimmed "/"))
      (let [[raw-cmd rest-text] (str/split trimmed #"\s+" 2)
            base-cmd            (-> raw-cmd
                                    (str/replace #"^/" "")
                                    (str/split #"@" 2)
                                    first
                                    str/lower-case)]
        (when (seq base-cmd)
          {:command  (keyword base-cmd)
           :raw-args (some-> rest-text str/trim not-empty)
           :args     (if (seq rest-text)
                       (str/split (str/trim rest-text) #"\s+")
                       [])})))))

(defn parse-amount
  "Parse Indonesian/shorthand amounts such as 50k, 1.5k, 125.000, 125,000, 125000, Rp50000, 1.5jt.
   Returns positive long integer in IDR, or nil if invalid."
  [raw]
  (when-let [s (some-> raw str/trim str/lower-case not-empty)]
    (let [no-rp (str/replace s #"^rp\s*" "")]
      (cond
        ;; Shorthand k (thousands) or jt/m (millions)
        (re-matches #"\d+(?:[.,]\d+)?(?:k|rb|jt|m)" no-rp)
        (let [[_ num-part unit] (re-matches #"(\d+(?:[.,]\d+)?)(k|rb|jt|m)" no-rp)
              normalized        (str/replace num-part "," ".")
              multiplier        (case unit
                                  ("k" "rb") 1000.0
                                  ("jt" "m") 1000000.0)
              val               (Math/round (* (Double/parseDouble normalized) multiplier))]
          (when (pos? val) val))

        ;; Grouped thousands like 125.000 or 125,000 (one or more .000 / ,000 groups)
        (re-matches #"\d{1,3}(?:\.\d{3})+" no-rp)
        (let [val (Long/parseLong (str/replace no-rp "." ""))]
          (when (pos? val) val))

        (re-matches #"\d{1,3}(?:,\d{3})+" no-rp)
        (let [val (Long/parseLong (str/replace no-rp "," ""))]
          (when (pos? val) val))

        ;; Plain digits
        (re-matches #"\d+" no-rp)
        (let [val (Long/parseLong no-rp)]
          (when (pos? val) val))

        :else nil))))

(defn- classify-modifier
  "Classify a trailing token after the amount into :category, :payment, :paid, or nil."
  [token]
  (let [k (str/lower-case token)]
    (cond
      (contains? category-aliases k) [:category (get category-aliases k)]
      (contains? payment-aliases k)  [:payment (get payment-aliases k)]
      (contains? paid-aliases k)     [:paid (get paid-aliases k)]
      :else                          nil)))

(defn infer-category
  "Infer canonical category from item text via whole-word/token matching, defaulting to \"Other\"."
  [item-text]
  (let [lower (str/lower-case (or item-text ""))]
    (or (some (fn [[kw cat]]
                (let [pattern (re-pattern (str "(?:^|\\s)" (java.util.regex.Pattern/quote kw) "(?:$|\\s)"))]
                  (when (re-find pattern lower) cat)))
              item-keyword->category)
        "Other")))

(defn- find-amount-index
  "Find the rightmost token index (> 0) that parses as an amount and whose following tokens
   are all recognized modifiers."
  [tokens]
  (let [n (count tokens)]
    (loop [idx (dec n)]
      (when (>= idx 1)
        (let [tok      (nth tokens idx)
              trailing (subvec tokens (inc idx))]
          (if (and (parse-amount tok)
                   (every? classify-modifier trailing))
            idx
            (recur (dec idx))))))))

(defn parse-expense-line
  "Parse one expense line into {:ok entry} or {:error {:line raw :reason str}}.
   Opts may include :date (LocalDate) and :zone (ZoneId)."
  ([line] (parse-expense-line line {}))
  ([line {:keys [date zone]}]
   (let [trimmed (some-> line str/trim)]
     (when (seq trimmed)
       (let [tokens (vec (str/split trimmed #"\s+"))]
         (if-let [amt-idx (find-amount-index tokens)]
           (let [item       (str/join " " (subvec tokens 0 amt-idx))
                 amount     (parse-amount (nth tokens amt-idx))
                 modifiers  (keep classify-modifier (subvec tokens (inc amt-idx)))
                 mod-map    (reduce (fn [acc [k v]] (assoc acc k v)) {} modifiers)
                 payment    (get mod-map :payment "Debit")
                 paid?      (if (contains? mod-map :paid)
                              (:paid mod-map)
                              (not= payment "Credit"))
                 category   (or (:category mod-map) (infer-category item))
                 local-date (or date (LocalDate/now (or zone (ZoneId/of "Asia/Jakarta"))))
                 date-str   (.format local-date DateTimeFormatter/ISO_LOCAL_DATE)
                 month-str  (subs date-str 0 7)]
             {:ok {:date       date-str
                   :month      month-str
                   :entry-type "Actual"
                   :item       item
                   :amount     amount
                   :category   category
                   :payment    payment
                   :paid?      paid?
                   :info       ""}})
           {:error {:line   trimmed
                    :reason "Could not find `<item> <amount>` (e.g. `kopi 25k` or `grab 45.000 transport cash`)"}}))))))

(defn parse-expenses
  "Parse multi-line expense text into {:entries [...] :errors [...]}."
  ([text] (parse-expenses text {}))
  ([text opts]
   (let [lines (->> (str/split-lines (or text ""))
                    (map str/trim)
                    (remove str/blank?))]
     (reduce
      (fn [acc line]
        (let [res (parse-expense-line line opts)]
          (cond
            (:ok res)    (update acc :entries conj (:ok res))
            (:error res) (update acc :errors conj (:error res))
            :else        acc)))
      {:entries [] :errors []}
      lines))))
