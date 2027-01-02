(ns protokin.system.server
  (:require
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [io.pedestal.connector :as conn]
   [io.pedestal.http.http-kit :as hk]
   [protokin.app.handler :as handler]
   [protokin.app.interceptors :as ix]))

(defn health-handler
  "GET /health: liveness plus the running release (APP_VERSION / APP_COMMIT)."
  [{:keys [app-version app-commit]}]
  (fn [_request]
    (ix/json-response 200 (cond-> {:status "ok" :version (or app-version "dev")}
                            app-commit (assoc :commit app-commit)))))

(defn build-routes
  [{:keys [config registry] :as deps}]
  (let [webhook-chain [ix/error-boundary
                       (ix/verify-secret (:webhook-secret config))
                       ix/json-body-params
                       (ix/resolve-tenant registry)
                       (handler/dispatch-update deps)]]
    #{["/health" :get (health-handler config) :route-name :health]
      ["/webhook" :post webhook-chain :route-name :webhook]}))

(defn make-connector
  "Create a Pedestal 0.8 http-kit connector from runtime dependencies
   ({:config :sheets :registry :telegram})."
  [{:keys [config] :as deps}]
  (-> (conn/default-connector-map "0.0.0.0" (:port config))
      (conn/with-routes (build-routes deps))
      (hk/create-connector nil)))

;; ---------------------------------------------------------------------------
;; Component

(defrecord HttpServer [config sheets registry telegram connector]
  component/Lifecycle
  (start [this]
    (if connector
      this
      (let [deps    {:config   config
                     :sheets   sheets
                     :registry registry
                     :telegram telegram}
            started (try
                      (conn/start! (make-connector deps))
                      (catch Exception e
                        (throw (ex-info (str "HTTP server: could not listen on port " (:port config))
                                        {:component :http-server :port (:port config)}
                                        e))))]
        (log/info "HTTP server: listening" {:port (:port config)})
        (assoc this :connector started))))
  (stop [this]
    (when connector
      (conn/stop! connector)
      (log/info "HTTP server: stopped"))
    (assoc this :connector nil)))

(defn new-http-server
  []
  (component/using (map->HttpServer {})
                   [:config :sheets :registry :telegram]))
