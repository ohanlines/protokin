(ns protokin.system.system-test
  (:require
    [charred.api :as json]
    [clojure.test :refer [deftest is testing]]
    [com.stuartsierra.component :as component]
    [hato.client :as hc]
    [protokin.system.core :as core]
    [protokin.system.sheets :as sheets]
    [protokin.system.telegram :as telegram])
  (:import
    (java.net ServerSocket)
    (java.security KeyPairGenerator)
    (java.util Base64)))

(defn- fake-sa-json
  "A syntactically valid Service Account JSON with a freshly generated RSA key."
  []
  (let [kp (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 2048)))
        b64 (.encodeToString (Base64/getMimeEncoder 64 (.getBytes "\n"))
                             (.getEncoded (.getPrivate kp)))
        pem (str "-----BEGIN PRIVATE KEY-----\n" b64 "\n-----END PRIVATE KEY-----\n")]
    (json/write-json-str {:type "service_account"
                          :project_id "test"
                          :private_key_id "kid"
                          :private_key pem
                          :client_email "bot@test.iam.gserviceaccount.com"
                          :client_id "1"
                          :token_uri "https://oauth2.googleapis.com/token"})))

(defn- free-port
  []
  (with-open [s (ServerSocket. 0)] (.getLocalPort s)))

(defn- test-config
  [overrides]
  (merge {:bot-token "test-token"
          :webhook-secret "secret"
          :registry-sheet-id "reg"
          :sa-json (fake-sa-json)
          :timezone "Asia/Jakarta"
          :startup-checks? false
          :port (free-port)}
         overrides))

(deftest system-lifecycle-test
  (let [cfg (test-config {})
        system (component/start (core/new-system cfg))]
    (try
      (testing "components are wired"
        (is (some? (get-in system [:http-client :client])))
        (let [c (get-in system [:http-client :client])]
          (is (identical? c (get-in system [:sheets :http-client])))
          (is (identical? c (get-in system [:telegram :http-client]))))
        (is (some? (get-in system [:sheets :credentials])))
        (is (= "test-token" (get-in system [:telegram :bot-token])))
        (is (= "reg" (get-in system [:registry :registry-sheet-id])))
        (is (identical? (:sheets system) (get-in system [:registry :sheets-client]))))
      (testing "HTTP server is listening"
        (let [resp (hc/get (str "http://localhost:" (:port cfg) "/health")
                           {:throw-exceptions? false})]
          (is (= 200 (:status resp)))))
      (finally
        (let [stopped (component/stop system)]
          (is (nil? (get-in stopped [:http-server :connector])))
          (is (nil? (get-in stopped [:http-client :client]))))))))

(deftest startup-check-failure-test
  (testing "a failing startup check aborts start and names the component"
    (with-redefs [sheets/access-token (fn [_] (throw (RuntimeException. "invalid_grant")))
                  telegram/get-me (fn [_] {:username "test_bot"})]
      (let [ex (try
                 (component/start (core/new-system (test-config {:startup-checks? true})))
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex))
        (is (= :sheets (:system-key (ex-data ex))))
        (is (re-find #"SA_JSON" (ex-message (ex-cause ex))))
        (component/stop (:system (ex-data ex)))))))

(deftest telegram-startup-check-message-test
  (testing "401/404 from getMe means the token was rejected"
    (is (re-find #"bot token rejected"
                 (telegram/startup-check-message
                  (ex-info "x" {:status 401 :description "Unauthorized"}))))
    (is (re-find #"bot token rejected"
                 (telegram/startup-check-message (ex-info "x" {:status 404})))))
  (testing "other HTTP errors report the status and description"
    (let [msg (telegram/startup-check-message
               (ex-info "x" {:status 502 :description "Bad Gateway"}))]
      (is (re-find #"HTTP 502 \(Bad Gateway\)" msg))
      (is (not (re-find #"token" msg)))))
  (testing "no HTTP response means a network problem, not a bad token"
    (let [msg (telegram/startup-check-message
               (java.net.http.HttpConnectTimeoutException. "HTTP connect timed out"))]
      (is (re-find #"cannot reach api\.telegram\.org" msg))
      (is (re-find #"HTTP connect timed out" msg))
      (is (not (re-find #"token" msg))))))
