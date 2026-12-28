(ns norma.reconcile
  "Pure declarative `.norma/` filesystem diff/reconcile planner and thin disk shell.

  Computes a pure typed Diff IR comparing desired canonical `.norma/` artifacts
  (`check-plan.yaml`, `effective-enforcement.yaml`, `stages/**`) and opted-in
  IDE/LSP `root_projection` files against an observed `{rel-path -> utf8-content}`
  map. Stale generated files are pruned strictly inside `<out-dir>/`, while
  unmanaged paths outside declared targets are never mutated or deleted."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result])
  (:import
   (java.nio.charset StandardCharsets)
   (java.nio.file Files LinkOption OpenOption Path)))

(set! *warn-on-reflection* true)

(def ^:const default-out-dir
  "Default managed output directory relative to repository root."
  ".norma")

(def ^:private action-op-order
  {:create 0
   :update 1
   :delete 2
   :unchanged 3})

(def ^:private ^"[Ljava.nio.file.LinkOption;" nofollow-options
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private ^"[Ljava.nio.file.OpenOption;" empty-open-options
  (make-array OpenOption 0))

;; ---------------------------------------------------------------------------
;; Pure path normalization & strict relative path containment
;; ---------------------------------------------------------------------------

(defn normalize-out-dir
  "Normalize `out-dir` to a clean relative path without leading/trailing slashes."
  [out-dir]
  (let [raw (if (or (nil? out-dir) (str/blank? (str out-dir)))
              default-out-dir
              (str out-dir))]
    (-> raw
        (str/replace "\\" "/")
        (str/replace #"^(\./)+" "")
        (str/replace #"/+$" ""))))

(defn validate-relative-path
  "Validate `rel-path` as a strictly contained relative POSIX path.

  Rejects non-strings, blank strings, NUL bytes, absolute paths, Windows drive
  prefixes, backslashes with drive letters, empty segments (`//`), `.`, and `..`."
  [rel-path]
  (cond
    (not (string? rel-path))
    (result/err :reconcile/invalid-path "Path must be a string")

    (str/blank? rel-path)
    (result/err :reconcile/invalid-path "Path must be non-blank")

    (str/includes? rel-path "\u0000")
    (result/err :reconcile/invalid-path
                "Path must not contain NUL bytes"
                [rel-path])

    (or (str/starts-with? rel-path "/")
        (str/starts-with? rel-path "\\")
        (boolean (re-find #"^[A-Za-z]:" rel-path)))
    (result/err :reconcile/path-escape
                (str "Absolute path is forbidden: '" rel-path "'")
                [rel-path])

    :else
    (let [normalized (str/replace rel-path "\\" "/")
          segments (str/split normalized #"/" -1)]
      (cond
        (some #(or (str/blank? %) (= "." %) (= ".." %)) segments)
        (result/err :reconcile/path-escape
                    (str "Path contains forbidden traversal or empty segment: '" rel-path "'")
                    [rel-path])

        :else
        (result/ok normalized)))))

(defn inside-out-dir?
  "Return true when normalized `rel-path` lies strictly inside `out-dir/`."
  [out-dir rel-path]
  (let [prefix (str (normalize-out-dir out-dir) "/")]
    (and (string? rel-path)
         (str/starts-with? rel-path prefix)
         (> (count rel-path) (count prefix)))))

;; ---------------------------------------------------------------------------
;; Pure desired-state assembly
;; ---------------------------------------------------------------------------

(defn- emit-artifact
  [data fmt]
  (case (or fmt "yaml")
    "json" (json/emit-string data)
    "yaml" (yaml/emit-string data)
    (result/err :reconcile/unsupported-format
                (str "Unsupported artifact format '" fmt "'; expected 'yaml' or 'json'"))))

(defn build-desired-state
  "Build canonical desired file maps from resolved artifacts and composed stage files.

  Options map keys:
  - `:out-dir` — managed output directory (default `\".norma\"`)
  - `:format` — `\"yaml\"` (default) or `\"json\"` for `check-plan` and `effective-enforcement`
  - `:check-plan` — optional `check-plan` map
  - `:effective-enforcement` — optional `effective-enforcement` map
  - `:staged-files` — optional map of `{rel-path -> content}` (e.g. `norma.compose` `:files`)
  - `:root-projections` — optional map of `{rel-path -> content}` (e.g. `norma.compose` `:root-projections`)

  Returns `(result/ok {:out-dir out-dir :norma {...} :root-projections {...}})`."
  [{:keys [out-dir format check-plan effective-enforcement staged-files root-projections]}]
  (let [norm-out (normalize-out-dir out-dir)
        ext (if (= "json" format) "json" "yaml")]
    (result/let-ok
     [_ (validate-relative-path norm-out)
      plan-str (if (some? check-plan)
                 (emit-artifact check-plan format)
                 (result/ok nil))
      eff-str (if (some? effective-enforcement)
                (emit-artifact effective-enforcement format)
                (result/ok nil))]
     (let [base-norma (cond-> (sorted-map)
                        (some? plan-str)
                        (assoc (str norm-out "/check-plan." ext) plan-str)

                        (some? eff-str)
                        (assoc (str norm-out "/effective-enforcement." ext) eff-str))
           merged-norma (into base-norma (or staged-files {}))
           norm-proj (into (sorted-map) (or root-projections {}))]
       (result/ok {:out-dir norm-out
                   :norma merged-norma
                   :root-projections norm-proj})))))

;; ---------------------------------------------------------------------------
;; Pure Diff IR, apply plan, and drift check
;; ---------------------------------------------------------------------------

(defn- normalize-desired-input
  [desired out-dir]
  (cond
    (not (map? desired))
    (result/err :reconcile/invalid-desired "Desired state must be a map")

    (or (contains? desired :norma) (contains? desired :root-projections))
    (let [norm-map (or (:norma desired) {})
          proj-map (or (:root-projections desired) {})]
      (if (and (map? norm-map) (map? proj-map))
        (result/ok {:norma norm-map :root-projections proj-map})
        (result/err :reconcile/invalid-desired
                    "Desired state :norma and :root-projections must be maps")))

    :else
    (let [grouped (reduce-kv
                   (fn [acc p content]
                     (if (inside-out-dir? out-dir p)
                       (assoc-in acc [:norma p] content)
                       (assoc-in acc [:root-projections p] content)))
                   {:norma {} :root-projections {}}
                   desired)]
      (result/ok grouped))))

(defn- validate-scoped-map
  [m scope out-dir]
  (result/let-ok
   [pairs
    (result/collect
     (for [[raw-path content] (sort-by key m)]
       (result/let-ok
        [clean-path (validate-relative-path raw-path)
         _ (cond
             (not (string? content))
             (result/err :reconcile/invalid-content
                         (str "Desired file content must be a UTF-8 string for '" clean-path "'")
                         [clean-path])

             (and (= scope :norma) (not (inside-out-dir? out-dir clean-path)))
             (result/err :reconcile/path-escape
                         (str "Managed :norma file '" clean-path
                              "' must reside inside '" out-dir "/'")
                         [clean-path])

             (and (= scope :root-projection) (inside-out-dir? out-dir clean-path))
             (result/err :reconcile/invalid-scope
                         (str "Root projection file '" clean-path
                              "' must not target managed directory '" out-dir "/'")
                         [clean-path])

             :else
             (result/ok nil))]
        (result/ok [clean-path content]))))]
   (result/ok (into (sorted-map) pairs))))

(defn- summarize-actions
  [actions]
  (let [counts (reduce
                (fn [acc {:keys [op]}]
                  (update acc op (fnil inc 0)))
                {:create 0 :update 0 :delete 0 :unchanged 0}
                actions)]
    (assoc counts :total (count actions))))

(defn diff-state
  "Compute a pure typed Diff IR comparing `desired` files against `observed` disk files.

  - `desired`: either `{:norma {path content} :root-projections {path content}}`
    or a flat `{path content}` map.
  - `observed`: map of `{rel-path -> utf8-content}` representing observed disk state.
  - `opts`: optional map `{:out-dir \".norma\"}`.

  Stale files in `observed` strictly inside `<out-dir>/` are scheduled as `:delete`.
  Files in `observed` outside `<out-dir>/` and not in `:root-projections` are never
  mutated or deleted."
  ([desired observed]
   (diff-state desired observed {}))
  ([desired observed opts]
   (let [out-dir (normalize-out-dir (or (:out-dir opts)
                                        (when (map? desired) (:out-dir desired))))]
     (if-not (map? observed)
       (result/err :reconcile/invalid-observed "Observed state must be a map of rel-path -> content")
       (result/let-ok
        [_ (validate-relative-path out-dir)
         scoped (normalize-desired-input desired out-dir)
         norma-desired (validate-scoped-map (:norma scoped) :norma out-dir)
         proj-desired (validate-scoped-map (:root-projections scoped) :root-projection out-dir)]
        (let [norm-observed (reduce-kv
                             (fn [acc k v]
                               (if (string? k)
                                 (assoc acc (str/replace k "\\" "/") v)
                                 acc))
                             {}
                             observed)
              desired-entries (concat
                               (map (fn [[p c]] [p :norma c]) norma-desired)
                               (map (fn [[p c]] [p :root-projection c]) proj-desired))
              desired-actions
              (map (fn [[path scope content]]
                     (let [obs (get norm-observed path)]
                       (cond
                         (nil? obs)
                         {:op :create
                          :path path
                          :scope scope
                          :desired content
                          :observed nil}

                         (= obs content)
                         {:op :unchanged
                          :path path
                          :scope scope
                          :desired content
                          :observed obs}

                         :else
                         {:op :update
                          :path path
                          :scope scope
                          :desired content
                          :observed obs})))
                   desired-entries)
              stale-deletes
              (->> norm-observed
                   (keep (fn [[obs-path obs-content]]
                           (when (and (inside-out-dir? out-dir obs-path)
                                      (not (contains? norma-desired obs-path)))
                             {:op :delete
                              :path obs-path
                              :scope :norma
                              :desired nil
                              :observed obs-content}))))
              actions (->> (concat desired-actions stale-deletes)
                           (sort-by :path)
                           vec)
              summary (summarize-actions actions)
              drift? (or (pos? (:create summary))
                         (pos? (:update summary))
                         (pos? (:delete summary)))]
          (result/ok {:out-dir out-dir
                      :actions actions
                      :summary summary
                      :drift? drift?})))))))

(defn plan-reconcile
  "Build an idempotent apply plan from `desired` and `observed` state maps."
  ([desired observed]
   (plan-reconcile desired observed {}))
  ([desired observed opts]
   (result/map-ok
    (diff-state desired observed opts)
    (fn [diff-ir]
      (let [apply-actions (->> (:actions diff-ir)
                               (remove #(= :unchanged (:op %)))
                               (sort-by (juxt #(get action-op-order (:op %) 9) :path))
                               vec)]
        {:out-dir (:out-dir diff-ir)
         :diff diff-ir
         :apply-actions apply-actions
         :summary (:summary diff-ir)
         :drift? (:drift? diff-ir)
         :idempotent? true})))))

(defn check-drift
  "Evaluate `--check` drift status without mutating disk.

  Returns `(result/ok {:drift? bool :exit-code 0|1 :diff diff-ir})`."
  ([desired observed]
   (check-drift desired observed {}))
  ([desired observed opts]
   (result/map-ok
    (diff-state desired observed opts)
    (fn [diff-ir]
      {:drift? (:drift? diff-ir)
       :exit-code (if (:drift? diff-ir) 1 0)
       :diff diff-ir}))))

;; ---------------------------------------------------------------------------
;; Thin I/O shell: symlink-safe containment, disk reader, and plan applier
;; ---------------------------------------------------------------------------

(defn- check-no-symlink-escape
  "Verify `rel-path` resolved under canonical `root-path` cannot escape via symlinks."
  [^Path root-path ^String rel-path]
  (let [segments (str/split rel-path #"/")]
    (loop [idx 0
           ^Path cur root-path]
      (if (>= idx (count segments))
        (let [^Path final-cand (if (Files/exists cur nofollow-options)
                                 (fs/canonicalize cur {:nofollow-links false})
                                 (.normalize cur))]
          (if (fs/starts-with? final-cand root-path)
            (result/ok cur)
            (result/err :reconcile/symlink-escape
                        (str "Path '" rel-path "' escapes root directory via symlink")
                        [rel-path])))
        (let [^Path next-p (.resolve cur ^String (nth segments idx))]
          (if (Files/exists next-p nofollow-options)
            (if (Files/isSymbolicLink next-p)
              (let [^Path target (fs/canonicalize next-p {:nofollow-links false})]
                (if (fs/starts-with? target root-path)
                  (recur (inc idx) target)
                  (result/err :reconcile/symlink-escape
                              (str "Symlink at '" rel-path "' points outside root directory")
                              [rel-path])))
              (let [^Path canon (fs/canonicalize next-p {:nofollow-links false})]
                (if (fs/starts-with? canon root-path)
                  (recur (inc idx) next-p)
                  (result/err :reconcile/symlink-escape
                              (str "Path '" rel-path "' escapes root directory")
                              [rel-path]))))
            (recur (inc idx) next-p)))))))

(defn resolve-contained-path
  "Resolve `rel-path` strictly inside `root-dir`, rejecting traversal and symlink escapes."
  [root-dir rel-path]
  (if (or (nil? root-dir) (str/blank? (str root-dir)))
    (result/err :reconcile/invalid-root "Root directory must be a non-empty path")
    (result/let-ok
     [clean-rel (validate-relative-path rel-path)]
     (let [^Path root-path (fs/canonicalize (fs/path root-dir) {:nofollow-links false})]
       (if-not (fs/directory? root-path)
         (result/err :reconcile/missing-root
                     (str "Root directory does not exist: " root-dir))
         (check-no-symlink-escape root-path clean-rel))))))

(defn- read-utf8
  [^Path p]
  (String. (Files/readAllBytes p) StandardCharsets/UTF_8))

(defn- walk-managed-dir
  [^Path root-path ^Path managed-dir]
  (if-not (Files/exists managed-dir nofollow-options)
    (result/ok {})
    (if (Files/isSymbolicLink managed-dir)
      (let [^Path target (fs/canonicalize managed-dir {:nofollow-links false})]
        (if-not (fs/starts-with? target root-path)
          (result/err :reconcile/symlink-escape
                      "Managed output directory is a symlink escaping root directory")
          (walk-managed-dir root-path target)))
      (let [entries (sort-by str (fs/glob managed-dir "**" {:hidden true :follow-links false}))]
        (result/let-ok
         [pairs
          (result/collect
           (for [^Path p entries
                 :when (or (Files/isRegularFile p nofollow-options)
                           (Files/isSymbolicLink p))]
             (let [rel-str (-> (str (fs/relativize root-path p))
                               (str/replace "\\" "/"))]
               (result/let-ok
                [safe-p (check-no-symlink-escape root-path rel-str)]
                (if (Files/isRegularFile safe-p nofollow-options)
                  (result/ok [rel-str (read-utf8 safe-p)])
                  (result/ok nil))))))]
         (result/ok (into (sorted-map) (keep identity pairs))))))))

(defn read-observed-state
  "Read observed files strictly inside `<root-dir>/<out-dir>/` plus any declared
  `:root-projection-paths`. Never scans unmanaged files outside declared targets."
  ([root-dir]
   (read-observed-state root-dir {}))
  ([root-dir {:keys [out-dir root-projection-paths]}]
   (let [norm-out (normalize-out-dir out-dir)]
     (if (or (nil? root-dir) (str/blank? (str root-dir)))
       (result/err :reconcile/invalid-root "Root directory must be a non-empty path")
       (let [^Path root-path (fs/canonicalize (fs/path root-dir) {:nofollow-links false})]
         (if-not (fs/directory? root-path)
           (result/err :reconcile/missing-root
                       (str "Root directory does not exist: " root-dir))
           (result/let-ok
            [_ (validate-relative-path norm-out)
             managed-path (check-no-symlink-escape root-path norm-out)
             managed-files (walk-managed-dir root-path managed-path)
             proj-pairs
             (result/collect
              (for [p (sort (distinct (or root-projection-paths [])))]
                (result/let-ok
                 [clean-p (validate-relative-path p)
                  safe-p (check-no-symlink-escape root-path clean-p)]
                 (if (Files/isRegularFile safe-p nofollow-options)
                   (result/ok [clean-p (read-utf8 safe-p)])
                   (result/ok nil)))))]
            (result/ok (into managed-files (keep identity proj-pairs))))))))))

(defn- prune-empty-parents!
  [^Path managed-root ^Path start-dir]
  (loop [^Path cur start-dir]
    (when (and (some? cur)
               (not= cur managed-root)
               (fs/starts-with? cur managed-root)
               (fs/directory? cur)
               (empty? (fs/list-dir cur)))
      (Files/deleteIfExists cur)
      (recur (.getParent cur)))))

(defn apply-plan!
  "Apply a reconcile plan (from `plan-reconcile` or `diff-state`) to `root-dir`.

  Performs a pre-flight containment check on every action before mutating disk.
  Refuses to delete any file whose `:scope` is not `:norma` or outside `<out-dir>/`."
  [root-dir plan]
  (let [out-dir (normalize-out-dir (:out-dir plan))
        raw-actions (or (:apply-actions plan)
                        (remove #(= :unchanged (:op %)) (:actions plan)))]
    (result/let-ok
     [managed-root (resolve-contained-path root-dir out-dir)
      checked-actions
      (result/collect
       (for [{:keys [op path scope] :as act} raw-actions]
         (result/let-ok
          [target-path (resolve-contained-path root-dir path)
           _ (if (and (= op :delete)
                      (or (not= scope :norma)
                          (not (inside-out-dir? out-dir path))))
               (result/err :reconcile/forbidden-delete
                           (str "Refusing to delete unmanaged path outside '" out-dir "/': '" path "'")
                           [path])
               (result/ok nil))]
          (result/ok (assoc act :target-path target-path)))))]
     (let [outcome
           (reduce
            (fn [acc {:keys [op path desired ^Path target-path]}]
              (case op
                :create
                (do
                  (when-let [parent (.getParent target-path)]
                    (fs/create-dirs parent))
                  (Files/write target-path
                               (.getBytes ^String desired StandardCharsets/UTF_8)
                               empty-open-options)
                  (update acc :created conj path))

                :update
                (do
                  (when-let [parent (.getParent target-path)]
                    (fs/create-dirs parent))
                  (Files/write target-path
                               (.getBytes ^String desired StandardCharsets/UTF_8)
                               empty-open-options)
                  (update acc :updated conj path))

                :delete
                (do
                  (Files/deleteIfExists target-path)
                  (prune-empty-parents! managed-root (.getParent target-path))
                  (update acc :deleted conj path))

                acc))
            {:created [] :updated [] :deleted []}
            checked-actions)]
       (result/ok (assoc outcome
                         :applied-count (+ (count (:created outcome))
                                           (count (:updated outcome))
                                           (count (:deleted outcome)))))))))
