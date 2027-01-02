(ns protokin.system.config-test
  (:require
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is testing]]
    [protokin.system.config :as config]))

(def ^:private sa-json
  "{\"type\":\"service_account\",\"private_key\":\"-----BEGIN-----\\nabc\\n-----END-----\\n\",\"client_email\":\"bot@p.iam.gserviceaccount.com\"}")

(deftest read-dotenv-test
  (let [f (doto (io/file (System/getProperty "java.io.tmpdir") (str "protokin-dotenv-" (random-uuid)))
            (.deleteOnExit))]
    (spit f (str "# comment\n"
                 "\n"
                 "BOT_TOKEN=123:abc=def\n"
                 "export WEBHOOK_SECRET=\"quoted secret\"\n"
                 "TEMPLATE_SHEET_URL='single'\n"
                 "SA_JSON=" sa-json "\n"
                 "EMPTY=\n"))
    (let [m (config/read-dotenv (.getPath f))]
      (testing "splits on the first ="
        (is (= "123:abc=def" (get m "BOT_TOKEN"))))
      (testing "strips export and quotes"
        (is (= "quoted secret" (get m "WEBHOOK_SECRET")))
        (is (= "single" (get m "TEMPLATE_SHEET_URL"))))
      (testing "keeps JSON escapes verbatim"
        (is (= sa-json (get m "SA_JSON")))
        (is (= "bot@p.iam.gserviceaccount.com"
               (:client_email (config/parse-sa-json (get m "SA_JSON"))))))
      (testing "skips comments, keeps empty values"
        (is (= "" (get m "EMPTY")))
        (is (not-any? #(.startsWith ^String % "#") (keys m)))))
    (testing "missing file yields {}"
      (is (= {} (config/read-dotenv "/nonexistent/.env"))))))

(deftest load-config-test
  (let [cfg (config/load-config {"TELEGRAM_BOT_TOKEN" " tok "
                                 "WEBHOOK_SECRET" "s"
                                 "REGISTRY_SHEET_ID" "r"
                                 "SA_JSON" sa-json
                                 "PORT" "9090"})]
    (is (= "tok" (:bot-token cfg)))
    (is (= 9090 (:port cfg)))
    (is (= "Asia/Jakarta" (:timezone cfg)))
    (is (= "bot@p.iam.gserviceaccount.com" (:sa-client-email cfg)))
    (is (true? (:startup-checks? cfg)))
    (is (= "dev" (:app-version cfg)) "no APP_VERSION means a local build")
    (is (nil? (:app-commit cfg)))
    (is (= cfg (config/validate-config! cfg))))
  (testing "APP_VERSION / APP_COMMIT come from the deploy script"
    (let [cfg (config/load-config {"APP_VERSION" "v1.4.0" "APP_COMMIT" "abc1234"})]
      (is (= "v1.4.0" (:app-version cfg)))
      (is (= "abc1234" (:app-commit cfg)))))
  (testing "STARTUP_CHECKS=false disables checks"
    (is (false? (:startup-checks? (config/load-config {"STARTUP_CHECKS" "FALSE"})))))
  (testing "validate-config! names missing vars"
    (let [ex (try (config/validate-config! (config/load-config {})) nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= [:bot-token :webhook-secret :registry-sheet-id :sa-json]
             (:missing (ex-data ex)))))))

(deftest env-report-test
  (let [report (into {} (map (juxt :name :status))
                     (config/env-report {"TELEGRAM_BOT_TOKEN" "x" "SA_JSON" "{}" "PORT" "  "}))]
    (is (= :set-via-alias (report "BOT_TOKEN")))
    (is (= :set (report "SA_JSON")))
    (is (= :missing (report "PORT")))
    (is (= :missing (report "WEBHOOK_SECRET")))))
