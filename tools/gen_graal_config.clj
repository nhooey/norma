(ns tools.gen-graal-config
  "Exercise every norma subcommand, codec, Malli schema, and classpath resource
  for GraalVM native-image tracing-agent reachability metadata generation.

  Usage with GraalVM tracing agent:
    java -agentlib:native-image-agent=config-merge-dir=resources/META-INF/native-image \\
         -cp <uberjar> clojure.main tools/gen_graal_config.clj"
  (:require
   [babashka.fs :as fs]
   [norma.capabilities :as caps]
   [norma.cli :as cli]
   [norma.codec.edn :as edn-codec]
   [norma.codec.json :as json]
   [norma.codec.toml :as toml]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.result :as result]
   [norma.shell.io :as sio]))

(set! *warn-on-reflection* true)

(def ^:private fixtures-dir
  (fs/path "spec" "fixtures" "cli"))

(defn- read-fixture
  [filename]
  (let [res (sio/read-utf8-file (fs/path fixtures-dir filename))]
    (when (result/err? res)
      (throw (ex-info (str "Missing fixture: " filename) res)))
    (:value res)))

(defn- assert-exit!
  [label expected {:keys [exit stderr]}]
  (when-not (= expected exit)
    (throw (ex-info (str "Tracing step '" label "' returned exit " exit
                         " (expected " expected "): " stderr)
                    {:label label :expected expected :actual exit}))))

(defn exercise-all!
  "Exercise all subcommands, codecs, schemas, and classpath resources in a temp dir."
  []
  (let [tmp (str (fs/create-temp-dir {:prefix "norma-graal-trace-"}))]
    (try
      ;; 1. Classpath resources & codecs
      (assert (result/ok? (defaults/load-shipped-defaults)))
      (assert (result/ok? (caps/load-shipped-snapshots)))
      (assert (result/ok? (yaml/parse-string "a: 1\nb: [x, y]\n")))
      (assert (result/ok? (json/parse-string "{\"a\":1}")))
      (assert (result/ok? (toml/parse-string "[lint]\nselect = [\"E501\"]\n")))
      (assert (result/ok? (toml/emit-string {"lint" {"select" ["E501"]}})))
      (assert (result/ok? (edn-codec/parse-string "{:linters {:unused-binding {:level :error}}}")))
      (assert (result/ok? (edn-codec/emit-string {:linters {:unused-binding {:level :error}}})))

      ;; 2. CLI subcommands
      (assert-exit! "version" 0 (cli/run-cli ["--version"]))
      (assert-exit! "help" 0 (cli/run-cli ["--help"]))
      (assert-exit! "targets-human" 0 (cli/run-cli ["targets" "list" "--format" "human"]))
      (assert-exit! "targets-json" 0 (cli/run-cli ["targets" "list" "--format" "json"]))
      (assert-exit! "targets-yaml" 0 (cli/run-cli ["targets" "list" "--format" "yaml"]))
      (assert-exit! "config-yaml" 0 (cli/run-cli ["config" "show" "--defaults" "--format" "yaml"]))
      (assert-exit! "config-json" 0 (cli/run-cli ["config" "show" "--defaults" "--format" "json"]))
      (assert-exit! "schema-export" 0 (cli/run-cli ["schema" "export" "--out" (str (fs/path tmp "schemas"))]))

      ;; 3. Full resolve / check / explain / audit-wiring / verify / run pipeline
      (sio/write-file-atomic! (fs/path tmp "norma.yaml") (read-fixture "graal-policy.yaml"))
      (sio/write-file-atomic! (fs/path tmp "checks.yaml") (read-fixture "graal-catalog.yaml"))
      (sio/write-file-atomic! (fs/path tmp "lefthook.yml") (read-fixture "lefthook.yml"))

      (let [common ["--repo" tmp "--policy" "norma.yaml" "--catalog" "checks.yaml"]]
        (assert-exit! "resolve" 0 (cli/run-cli (into ["resolve" "--out" ".norma"] common)))
        (assert-exit! "check" 0 (cli/run-cli (into ["check" "--dir" ".norma"] common)))
        (assert-exit! "explain-human" 0 (cli/run-cli (into ["explain" "--format" "human"] common)))
        (assert-exit! "explain-json" 0 (cli/run-cli (into ["explain" "--format" "json"] common)))
        (assert-exit! "explain-yaml" 0 (cli/run-cli (into ["explain" "--format" "yaml"] common)))
        (assert-exit! "explain-md" 0 (cli/run-cli (into ["explain" "--format" "markdown-comment"] common)))
        (assert-exit! "audit-wiring" 0 (cli/run-cli (into ["audit-wiring" "--format" "json"] common)))
        (assert-exit! "verify" 0 (cli/run-cli (into ["verify" "--dir" ".norma" "--format" "json"] common)))
        (assert-exit! "run-skipped" 0 (cli/run-cli ["run" "--repo" tmp "--stage" "pre-tool" "--format" "sarif"]))
        (assert-exit! "run-canonical" 0 (cli/run-cli ["run" "--repo" tmp "--stage" "pre-tool"
                                                      "--harness-protocol" "canonical-v1"]))
        (assert-exit! "run-ag" 0 (cli/run-cli ["run" "--repo" tmp "--stage" "pre-tool"
                                               "--harness" "antigravity-cli"])))
      :ok
      (finally
        (fs/delete-tree tmp)))))

(defn -main
  [& _args]
  (exercise-all!)
  (println "GraalVM reachability exercise completed successfully."))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
