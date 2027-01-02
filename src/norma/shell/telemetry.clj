(ns norma.shell.telemetry
  "Thin effectful shell for locked, privacy-clean XDG telemetry JSONL shards.

  Appends validated `:norma/TelemetryEvent` lines to
  `$XDG_STATE_HOME/norma/telemetry/events-YYYY-MM.jsonl` inside a `0o700`
  directory with `0o600` file permissions and advisory `FileChannel/lock`
  mutual exclusion. All write errors fail open without crashing commands."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.telemetry :as telemetry])
  (:import
   (java.nio ByteBuffer)
   (java.nio.channels FileChannel)
   (java.nio.charset StandardCharsets)
   (java.nio.file Files OpenOption Path StandardOpenOption)
   (java.nio.file.attribute PosixFilePermissions)
   (java.time Instant)
   (java.time.temporal ChronoUnit)))

(set! *warn-on-reflection* true)

(def ^:private telemetry-lock-monitor
  "Intra-JVM monitor complementing cross-process advisory `FileChannel/lock`."
  (Object.))

(def ^:private dir-perms-0700
  (PosixFilePermissions/fromString "rwx------"))

(def ^:private file-perms-0600
  (PosixFilePermissions/fromString "rw-------"))

(defn- set-posix-perms-best-effort!
  [^Path p perms]
  (try
    (Files/setPosixFilePermissions p perms)
    (catch UnsupportedOperationException _
      nil)))

(defn telemetry-dir
  "Resolve `$XDG_STATE_HOME/norma/telemetry` (falling back to `$HOME/.local/state/norma/telemetry`)."
  [env]
  (let [xdg (or (get env "XDG_STATE_HOME")
                (System/getenv "XDG_STATE_HOME"))
        home (or (get env "HOME")
                 (System/getenv "HOME")
                 (System/getProperty "user.home"))]
    (cond
      (and (string? xdg) (not (str/blank? xdg)))
      (fs/path xdg "norma" "telemetry")

      (and (string? home) (not (str/blank? home)))
      (fs/path home ".local" "state" "norma" "telemetry")

      :else nil)))

(defn- ensure-private-dir!
  [^Path dir]
  (when-not (Files/exists dir (make-array java.nio.file.LinkOption 0))
    (Files/createDirectories dir (make-array java.nio.file.attribute.FileAttribute 0)))
  (set-posix-perms-best-effort! dir dir-perms-0700)
  dir)

(defn- write-buffer-all!
  [^FileChannel ch ^ByteBuffer buf]
  (while (.hasRemaining buf)
    (.write ch buf)))

(defn append-events!
  "Append validated `:norma/TelemetryEvent` maps to the monthly JSONL shard under
  `telemetry-dir` (or `$XDG_STATE_HOME/norma/telemetry`) with `0o700`/`0o600`
  permissions and exclusive `FileChannel/lock` locking.

  Always fails open on I/O errors: returns `{:ok true :written N :path <str>}`
  or `{:ok false :error <str>}` and never throws."
  [events {:keys [env telemetry-dir-override timestamp]}]
  (try
    (let [ev-vec (vec (or events []))]
      (if (empty? ev-vec)
        {:ok true :written 0 :path nil}
        (let [^Path dir (if telemetry-dir-override
                          (fs/path telemetry-dir-override)
                          (telemetry-dir (or env {})))]
          (if-not dir
            {:ok false :error "Unable to resolve XDG_STATE_HOME or HOME for telemetry"}
            (let [valid-events (filterv #(result/ok? (schema/validate "telemetry-event" %)) ev-vec)]
              (if (empty? valid-events)
                {:ok true :written 0 :path nil}
                (let [_ (ensure-private-dir! dir)
                      ts (or timestamp (get (first valid-events) "timestamp"))
                      shard-name (telemetry/shard-filename ts)
                      ^Path lock-path (.resolve dir ".telemetry.lock")
                      ^Path shard-path (.resolve dir ^String shard-name)
                      lines-str (str/join
                                 ""
                                 (keep (fn [ev]
                                         (let [r (json/emit-string ev {:pretty? false})]
                                           (when (result/ok? r)
                                             ;; Compact single-line JSONL ending in exactly one LF
                                             (str (str/trim-newline (:value r)) "\n"))))
                                       valid-events))
                      payload-bytes (.getBytes lines-str StandardCharsets/UTF_8)]
                  (locking telemetry-lock-monitor
                    (with-open [^FileChannel lock-ch
                                (FileChannel/open lock-path
                                                  (into-array OpenOption
                                                              [StandardOpenOption/CREATE
                                                               StandardOpenOption/WRITE]))]
                      (set-posix-perms-best-effort! lock-path file-perms-0600)
                      (let [fl (.lock lock-ch)]
                        (try
                          (with-open [^FileChannel data-ch
                                      (FileChannel/open shard-path
                                                        (into-array OpenOption
                                                                    [StandardOpenOption/CREATE
                                                                     StandardOpenOption/WRITE
                                                                     StandardOpenOption/APPEND]))]
                            (set-posix-perms-best-effort! shard-path file-perms-0600)
                            (write-buffer-all! data-ch (ByteBuffer/wrap payload-bytes))
                            (.force data-ch false))
                          (finally
                            (.release fl))))))
                  {:ok true
                   :written (count valid-events)
                   :path (str shard-path)})))))))
    (catch Throwable t
      {:ok false
       :error (or (.getMessage t) (.getName (class t)))})))

(defn record-stage-run!
  "Project and append telemetry events for a completed `stage-ir` fail-open.

  Automatically skipped when `--stage nix-check`, `NORMA_TELEMETRY=off`, or
  zero non-suppressed findings/reminders occurred."
  [stage-ir {:keys [stage env repo-dir repo-id harness model-id rule-modes
                    skill skill-revision timestamp telemetry-dir-override]}]
  (let [effective-stage (or stage (get-in stage-ir [:stage_report "stage"]))
        env-map (or env {})]
    (if (telemetry/telemetry-disabled? effective-stage env-map)
      {:ok true :written 0 :skipped true}
      (let [ts (or timestamp
                   (str (.truncatedTo (Instant/now) ChronoUnit/SECONDS)))
            eff-repo-id (telemetry/canonical-repo-id
                         (or repo-id (get env-map "NORMA_REPO_ID"))
                         repo-dir)
            eff-model (or model-id (get env-map "NORMA_MODEL_ID"))
            events (telemetry/stage-report->telemetry-events
                    stage-ir
                    {:timestamp ts
                     :rule-modes rule-modes
                     :harness harness
                     :model-id eff-model
                     :repo-id eff-repo-id
                     :skill skill
                     :skill-revision skill-revision})]
        (if (telemetry/should-emit? {:stage effective-stage
                                     :env env-map
                                     :events events})
          (append-events! events {:env env-map
                                  :telemetry-dir-override telemetry-dir-override
                                  :timestamp ts})
          {:ok true :written 0 :skipped true})))))

(defn read-telemetry-shards
  "Read and parse all `events-*.jsonl` shards from `telemetry-dir` (or
  `$XDG_STATE_HOME/norma/telemetry`). Returns `(result/ok {:events [...] :shards [...] :malformed-lines N})`."
  [{:keys [env telemetry-dir-override]}]
  (let [^Path dir (if telemetry-dir-override
                    (fs/path telemetry-dir-override)
                    (telemetry-dir (or env {})))]
    (if (or (nil? dir) (not (fs/directory? dir)))
      (result/ok {:events [] :shards [] :malformed-lines 0})
      (try
        (let [shard-paths (->> (fs/list-dir dir "events-*.jsonl")
                               (filter fs/regular-file?)
                               (sort-by #(str (fs/file-name %)))
                               vec)]
          (loop [remaining shard-paths
                 events []
                 malformed (long 0)]
            (if (empty? remaining)
              (result/ok {:events events
                          :shards (mapv #(str (fs/file-name %)) shard-paths)
                          :malformed-lines malformed})
              (let [p (first remaining)
                    content (slurp (str p))
                    lines (remove str/blank? (str/split-lines content))
                    [evs bad] (reduce
                               (fn [[acc-e acc-b] ln]
                                 (let [r (json/parse-string ln)]
                                   (if (and (result/ok? r) (map? (:value r)))
                                     [(conj acc-e (:value r)) acc-b]
                                     [acc-e (inc acc-b)])))
                               [events malformed]
                               lines)]
                (recur (rest remaining) evs (long bad))))))
        (catch Exception e
          (result/err :io/read-failed
                      (str "Failed to read telemetry shards in '" dir "': " (.getMessage e))
                      [(str dir)]))))))
