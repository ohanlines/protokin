(ns protokin.server
  (:gen-class)
  (:require
    [clojure.tools.logging :as log]
    [io.pedestal.connector :as conn]
    [io.pedestal.http.http-kit :as hk]
    [protokin.config :as config]
    [protokin.handler :as handler]
    [protokin.interceptors :as ix]
    [protokin.registry :as registry]
    [protokin.sheets :as sheets]
    [protokin.telegram :as telegram]))

(defn health-handler
  [_request]
  (ix/json-response 200 {:status "ok"}))

(defn build-routes
  [{:keys [config registry] :as deps}]
  (let [webhook-chain [ix/error-boundary
                       (ix/verify-secret (:webhook-secret config))
                       ix/json-body-params
                       (ix/resolve-tenant registry)
                       (handler/dispatch-update deps)]]
    #{["/health" :get health-handler :route-name :health]
      ["/webhook" :post webhook-chain :route-name :webhook]}))

(defn make-connector
  "Create a Pedestal 0.8 http-kit connector from runtime dependencies."
  [{:keys [config] :as deps}]
  (-> (conn/default-connector-map "0.0.0.0" (:port config))
      (conn/with-routes (build-routes deps))
      (hk/create-connector nil)))

(defn make-deps
  "Construct live runtime dependencies from validated config."
  [cfg]
  (let [http-client (sheets/make-http-client)
        creds (sheets/credentials-from-json (:sa-json cfg))
        sheets-client {:http-client http-client
                       :credentials creds}
        reg (registry/make-registry sheets-client (:registry-sheet-id cfg))
        tg-client (telegram/make-client http-client (:bot-token cfg))]
    {:config cfg
     :http-client http-client
     :sheets sheets-client
     :registry reg
     :telegram tg-client}))

(defn -main
  [& _args]
  (let [cfg (-> (config/load-config) config/validate-config!)
        deps (make-deps cfg)
        connector (conn/start! (make-connector deps))]
    (log/info "Protokin webhook server started" {:port (:port cfg)})
    (.addShutdownHook
      (Runtime/getRuntime)
      (Thread. #(conn/stop! connector)))
    @(promise)))
