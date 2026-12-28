(ns norma.core
  "Minimal CLI entrypoint and version metadata for norma."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:gen-class))

(defn version
  "Return the packaged norma version string from resources/norma/VERSION."
  []
  (if-let [res (io/resource "norma/VERSION")]
    (str/trim (slurp res))
    "0.0.0-dev"))

(defn usage-text
  "Return the top-level CLI usage summary."
  []
  (str "norma " (version) "\n"
       "Usage: norma [--help | --version]\n"))

(defn dispatch-args
  "Pure CLI argument dispatch returning an {:exit :out :err} response map."
  [args]
  (let [flag (first args)]
    (cond
      (or (empty? args) (#{"-h" "--help"} flag))
      {:exit 0
       :out (usage-text)
       :err ""}

      (#{"-v" "--version"} flag)
      {:exit 0
       :out (str "norma " (version) "\n")
       :err ""}

      :else
      {:exit 2
       :out ""
       :err (str "norma: unknown option or command: " flag "\n" (usage-text))})))

(defn -main
  "CLI entrypoint."
  [& args]
  (let [{:keys [exit out err]} (dispatch-args args)]
    (when-not (str/blank? out)
      (print out)
      (flush))
    (when-not (str/blank? err)
      (binding [*out* *err*]
        (print err)
        (flush)))
    (when-not (zero? exit)
      (System/exit exit))))
