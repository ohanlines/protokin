(ns user
  "REPL entry point. Start a REPL with the :dev alias, then:

     (env-check)  ; which env vars are set (values never printed)
     (go)         ; build config from .env + process env, start the system
     (reset)      ; stop, reload changed namespaces, start again
     (halt)       ; stop the system
     crepl/system ; the running system map

   Set STARTUP_CHECKS=false in .env to skip the live Sheets/Telegram/Registry checks."
  (:require
    [clojure.tools.namespace.repl :as tn]
    [com.stuartsierra.component.repl :as crepl]))

;; Only reload app code. dev/ holds old POC scripts that must not be loaded.
(tn/set-refresh-dirs "src")

(def dotenv-path ".env")

(defn env-map
  ".env values, overridden by vars already set in the process env (dotenv convention)."
  []
  (merge ((requiring-resolve 'protokin.system.config/read-dotenv) dotenv-path)
         (into {} (System/getenv))))

(defn env-check
  []
  ((requiring-resolve 'protokin.system.config/print-env-report) (env-map)))

(defn dev-config
  []
  (let [load-config (requiring-resolve 'protokin.system.config/load-config)
        validate!   (requiring-resolve 'protokin.system.config/validate-config!)]
    (validate! (load-config (env-map)))))

;; requiring-resolve at call time so (reset) always picks up freshly reloaded code.
(crepl/set-init
  (fn [_]
    ((requiring-resolve 'protokin.system.core/new-system) (dev-config))))

(defn go [] (crepl/start))
(defn halt [] (crepl/stop))
(defn reset [] (crepl/reset))

(comment
  (env-check)
  (go)
  (keys crepl/system)
  (reset)
  (halt))
