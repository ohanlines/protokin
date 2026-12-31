(ns protokin.test-runner
  (:require
    [clojure.test :as t]
    [protokin.app.parser-test]
    [protokin.app.rab-test]
    [protokin.app.registry-test]
    [protokin.system.config-test]
    [protokin.system.sheets-test]
    [protokin.system.system-test]
    [protokin.webhook-test]))

(defn -main
  [& _args]
  (let [{:keys [fail error]} (t/run-tests 'protokin.app.parser-test
                                          'protokin.app.rab-test
                                          'protokin.app.registry-test
                                          'protokin.system.config-test
                                          'protokin.system.sheets-test
                                          'protokin.system.system-test
                                          'protokin.webhook-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
