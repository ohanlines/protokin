(ns protokin.system.core
  (:gen-class)
  (:require
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [protokin.app.registry :as registry]
   [protokin.system.config :as config]
   [protokin.system.server :as server]
   [protokin.system.sheets :as sheets]
   [protokin.system.telegram :as telegram]))

(defn new-system
  "Build the component system from a validated config map.
   Start order: config -> http-client -> sheets/telegram -> registry -> http-server."
  [cfg]
  (component/system-map
   :config      cfg
   :http-client (sheets/new-http-client)
   :sheets      (sheets/new-sheets-client)
   :telegram    (telegram/new-telegram-client)
   :registry    (registry/new-registry)
   :http-server (server/new-http-server)))

(defn- root-cause-message
  [^Throwable e]
  (->> (iterate ex-cause e)
       (take-while some?)
       (map ex-message)
       (remove nil?)
       distinct))

(defn -main
  [& _args]
  (let [cfg    (try
                 (-> (config/load-config) config/validate-config!)
                 (catch Exception e
                   (log/error (ex-message e))
                   (System/exit 1)))
        system (try
                 (component/start (new-system cfg))
                 (catch Exception e
                   (let [{:keys [system system-key]} (ex-data e)]
                     (log/error e "System failed to start"
                                {:component system-key
                                 :causes    (root-cause-message e)})
                     (when system
                       (try (component/stop system) (catch Exception _ nil)))
                     (System/exit 1))))]
    (log/info "Protokin webhook server started" {:port    (:port cfg)
                                                 :version (:app-version cfg)
                                                 :commit  (:app-commit cfg)})
    (.addShutdownHook
     (Runtime/getRuntime)
     (Thread. ^Runnable #(component/stop system)))
    @(promise)))
