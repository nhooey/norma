(ns norma.core
  "CLI entrypoint and version metadata for `norma`."
  (:require
   [norma.cli :as cli])
  (:gen-class))

(set! *warn-on-reflection* true)

(defn version
  "Return the packaged `norma` version string from `resources/norma/VERSION`."
  []
  (cli/version))

(defn usage-text
  "Return the top-level CLI usage summary."
  []
  (cli/usage-text))

(defn dispatch-args
  "Pure CLI argument dispatch returning an `{:exit :out :err}` response map."
  [args]
  (let [{:keys [exit stdout stderr]} (cli/run-cli args)]
    {:exit exit
     :out stdout
     :err stderr}))

(defn -main
  "CLI entrypoint delegating to `norma.cli/-main`."
  [& args]
  (apply cli/-main args))
