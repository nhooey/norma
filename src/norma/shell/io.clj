(ns norma.shell.io
  "Thin effectful filesystem I/O shell for `norma`.

  Provides canonical path and symlink containment via `babashka.fs`, atomic
  same-directory writes (`Files/move` with `ATOMIC_MOVE`), per-file advisory
  locking (`java.nio.channels.FileChannel/lock` paired with an in-JVM
  `ReentrantLock` so concurrent threads and processes both serialize safely),
  and pure unified diff generation for `post-edit` autofix reporting."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [norma.reconcile :as reconcile]
   [norma.result :as result])
  (:import
   (java.io IOException)
   (java.nio.channels FileChannel FileLock)
   (java.nio.charset StandardCharsets)
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files LinkOption OpenOption Path StandardCopyOption StandardOpenOption)
   (java.nio.file.attribute FileAttribute)
   (java.security MessageDigest)
   (java.util.concurrent ConcurrentHashMap TimeUnit)
   (java.util.concurrent.locks ReentrantLock)))

(set! *warn-on-reflection* true)

(def ^:private ^"[Ljava.nio.file.LinkOption;" nofollow-options
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private ^"[Ljava.nio.file.LinkOption;" empty-link-options
  (make-array LinkOption 0))

(def ^:private ^"[Ljava.nio.file.OpenOption;" empty-open-options
  (make-array OpenOption 0))

(def ^:private ^"[Ljava.nio.file.OpenOption;" lock-open-options
  (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))

(def ^:private ^"[Ljava.nio.file.CopyOption;" atomic-move-options
  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING
                          StandardCopyOption/ATOMIC_MOVE]))

(def ^:private ^"[Ljava.nio.file.CopyOption;" replace-move-options
  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))

(def ^:private ^"[Ljava.nio.file.attribute.FileAttribute;" empty-file-attrs
  (make-array FileAttribute 0))

(def ^:private ^ConcurrentHashMap jvm-file-locks
  (ConcurrentHashMap.))

;; ---------------------------------------------------------------------------
;; Canonical path and symlink containment
;; ---------------------------------------------------------------------------

(defn canonicalize-path
  "Return the canonical `Path` for `p`, resolving symlinks."
  ^Path [p]
  (fs/canonicalize (fs/path p) {:nofollow-links false}))

(defn contained-path?
  "Return true when `candidate` lies inside or equals `root` after canonicalization."
  [root candidate]
  (try
    (let [^Path root-p (canonicalize-path root)
          ^Path cand-p (if (Files/exists (fs/path candidate) nofollow-options)
                         (canonicalize-path candidate)
                         (.normalize (fs/path candidate)))]
      (fs/starts-with? cand-p root-p))
    (catch Exception _
      false)))

(defn resolve-contained-path
  "Resolve `rel-path` strictly inside `root-dir`, rejecting traversal and symlink escapes.
  Returns `(result/ok ^Path ...)` or `(result/err ...)`."
  [root-dir rel-path]
  (reconcile/resolve-contained-path root-dir rel-path))

(defn read-utf8-file
  "Read a regular file as UTF-8, returning `(result/ok string)` or `(result/err :io/... ...)`."
  [path]
  (try
    (let [^Path p (fs/path path)]
      (cond
        (not (Files/exists p nofollow-options))
        (result/err :io/file-not-found
                    (str "File not found: " path)
                    [(str path)])

        (not (Files/isRegularFile p empty-link-options))
        (result/err :io/not-a-file
                    (str "Path is not a regular file: " path)
                    [(str path)])

        :else
        (result/ok (String. (Files/readAllBytes p) StandardCharsets/UTF_8))))
    (catch IOException e
      (result/err :io/read-failed
                  (str "Failed to read '" path "': " (.getMessage e))
                  [(str path)]))))

(defn read-contained-file
  "Read `rel-path` strictly inside `root-dir` as UTF-8."
  [root-dir rel-path]
  (result/let-ok
   [^Path p (resolve-contained-path root-dir rel-path)]
   (read-utf8-file p)))

;; ---------------------------------------------------------------------------
;; Atomic file writes and atomic reconcile plan application
;; ---------------------------------------------------------------------------

(defn write-file-atomic!
  "Write UTF-8 `content` to `target-path` atomically using a temp file in the
  same directory followed by `Files/move` (`ATOMIC_MOVE` with fallback to
  `REPLACE_EXISTING` on filesystems without atomic move support)."
  [target-path ^String content]
  (try
    (let [^Path target (.toAbsolutePath (fs/path target-path))
          ^Path parent (.getParent target)]
      (when parent
        (fs/create-dirs parent))
      (let [^Path tmp (Files/createTempFile parent ".norma-tmp-" ".tmp" empty-file-attrs)
            bytes (.getBytes content StandardCharsets/UTF_8)]
        (try
          (Files/write tmp bytes empty-open-options)
          (try
            (Files/move tmp target atomic-move-options)
            (catch AtomicMoveNotSupportedException _
              (Files/move tmp target replace-move-options)))
          (result/ok {:path (str target)
                      :bytes (alength bytes)})
          (finally
            (try
              (Files/deleteIfExists tmp)
              (catch Exception _ nil))))))
    (catch Exception e
      (result/err :io/write-failed
                  (str "Failed to write '" target-path "': " (.getMessage e))
                  [(str target-path)]))))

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

(defn apply-reconcile-plan-atomic!
  "Apply a `norma.reconcile` plan to `root-dir` using atomic same-directory writes
  and strict pre-flight symlink containment checks."
  [root-dir plan]
  (let [out-dir (reconcile/normalize-out-dir (:out-dir plan))
        raw-actions (or (:apply-actions plan)
                        (remove #(= :unchanged (:op %)) (:actions plan)))]
    (result/let-ok
     [^Path managed-root (resolve-contained-path root-dir out-dir)
      checked-actions
      (result/collect
       (for [{:keys [op path scope] :as act} raw-actions]
         (result/let-ok
          [target-path (resolve-contained-path root-dir path)
           _ (if (and (= op :delete)
                      (or (not= scope :norma)
                          (not (reconcile/inside-out-dir? out-dir path))))
               (result/err :reconcile/forbidden-delete
                           (str "Refusing to delete unmanaged path outside '" out-dir "/': '" path "'")
                           [path])
               (result/ok nil))]
          (result/ok (assoc act :target-path target-path)))))]
     (loop [remaining checked-actions
            acc {:created [] :updated [] :deleted []}]
       (if (empty? remaining)
         (result/ok (assoc acc
                           :applied-count (+ (count (:created acc))
                                             (count (:updated acc))
                                             (count (:deleted acc)))))
         (let [{:keys [op path desired ^Path target-path]} (first remaining)]
           (case op
             (:create :update)
             (let [w (write-file-atomic! target-path desired)]
               (if (result/err? w)
                 w
                 (recur (rest remaining)
                        (update acc (if (= op :create) :created :updated) conj path))))

             :delete
             (let [del-res (try
                             (Files/deleteIfExists target-path)
                             (prune-empty-parents! managed-root (.getParent target-path))
                             (result/ok nil)
                             (catch Exception e
                               (result/err :io/delete-failed
                                           (str "Failed to delete '" path "': " (.getMessage e))
                                           [path])))]
               (if (result/err? del-res)
                 del-res
                 (recur (rest remaining)
                        (update acc :deleted conj path))))

             (recur (rest remaining) acc))))))))

;; ---------------------------------------------------------------------------
;; Per-file advisory locking (`FileChannel/lock` + in-JVM ReentrantLock)
;; ---------------------------------------------------------------------------

(defn- sha256-hex
  ^String [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        digest (.digest md (.getBytes s StandardCharsets/UTF_8))
        sb (StringBuilder. (* 2 (alength digest)))]
    (dotimes [i (alength digest)]
      (.append sb (format "%02x" (bit-and 0xff (aget digest i)))))
    (.toString sb)))

(defn- default-lock-dir
  ^Path []
  (fs/path (System/getProperty "java.io.tmpdir" "/tmp") "norma-file-locks"))

(defn- lock-file-for
  ^Path [target-path lock-dir]
  (let [^Path canon (let [p (fs/path target-path)]
                      (if (Files/exists p nofollow-options)
                        (canonicalize-path p)
                        (.normalize (.toAbsolutePath p))))
        ^Path dir (if lock-dir (fs/path lock-dir) (default-lock-dir))]
    (fs/create-dirs dir)
    (.resolve dir (str (sha256-hex (str canon)) ".lock"))))

(defn- acquire-jvm-lock!
  ^ReentrantLock [^String lock-key timeout-ms]
  (let [^ReentrantLock l (.computeIfAbsent jvm-file-locks
                                           lock-key
                                           (reify java.util.function.Function
                                             (apply [_ _] (ReentrantLock. true))))]
    (if (some? timeout-ms)
      (when (.tryLock l (long timeout-ms) TimeUnit/MILLISECONDS)
        l)
      (do (.lock l)
          l))))

(defn- acquire-channel-lock!
  ^FileLock [^FileChannel ch timeout-ms]
  (if (nil? timeout-ms)
    (.lock ch)
    (let [deadline (+ (System/nanoTime) (* (long timeout-ms) 1000000))]
      (loop []
        (if-let [fl (.tryLock ch)]
          fl
          (if (>= (System/nanoTime) deadline)
            nil
            (do
              (Thread/sleep 5)
              (recur))))))))

(defn with-file-lock
  "Acquire a per-file advisory lock (in-JVM `ReentrantLock` + OS `FileChannel/lock`)
  for `target-path`, invoke `(f)`, and release the lock cleanly in `finally`.

  Options:
  - `:lock-dir` — optional directory for sidecar `.lock` files (defaults to `java.io.tmpdir/norma-file-locks`)
  - `:timeout-ms` — optional maximum wait time in milliseconds

  Returns the return value of `(f)`, or `(result/err :io/lock-timeout ...)` if `:timeout-ms` expires."
  ([target-path f]
   (with-file-lock target-path {} f))
  ([target-path {:keys [lock-dir timeout-ms]} f]
   (let [^Path lock-path (lock-file-for target-path lock-dir)
         lock-key (str lock-path)]
     (if-let [^ReentrantLock jvm-lock (acquire-jvm-lock! lock-key timeout-ms)]
       (try
         (with-open [^FileChannel ch (FileChannel/open lock-path lock-open-options)]
           (if-let [^FileLock fl (acquire-channel-lock! ch timeout-ms)]
             (try
               (f)
               (finally
                 (when (.isValid fl)
                   (.release fl))))
             (result/err :io/lock-timeout
                         (str "Timed out waiting for advisory file lock on '" target-path "'")
                         [(str target-path)])))
         (finally
           (.unlock jvm-lock)))
       (result/err :io/lock-timeout
                   (str "Timed out waiting for file lock on '" target-path "'")
                   [(str target-path)])))))

;; ---------------------------------------------------------------------------
;; Pure unified diff generation for `post-edit` autofix mutations
;; ---------------------------------------------------------------------------

(defn- split-lines-preserving
  [^String s]
  (if (str/blank? s)
    (if (empty? s) [] (str/split s #"\n" -1))
    (let [trimmed (if (str/ends-with? s "\n")
                    (subs s 0 (dec (.length s)))
                    s)]
      (str/split trimmed #"\n" -1))))

(defn- lcs-table
  [a b]
  (let [n (count a)
        m (count b)
        dp (make-array Integer/TYPE (inc n) (inc m))]
    (loop [i (dec n)]
      (when (>= i 0)
        (let [ai (nth a i)
              ^ints row-i (aget ^"[[I" dp i)
              ^ints row-next (aget ^"[[I" dp (inc i))]
          (loop [j (dec m)]
            (when (>= j 0)
              (aset row-i j
                    (if (= ai (nth b j))
                      (inc (aget row-next (inc j)))
                      (max (aget row-next j) (aget row-i (inc j)))))
              (recur (dec j)))))
        (recur (dec i))))
    dp))

(defn- diff-ops
  [a b]
  (let [n (count a)
        m (count b)
        dp (lcs-table a b)]
    (loop [i 0
           j 0
           ops (transient [])]
      (cond
        (and (< i n) (< j m) (= (nth a i) (nth b j)))
        (recur (inc i) (inc j) (conj! ops [:ctx (nth a i)]))

        (and (< i n)
             (or (= j m)
                 (>= (aget ^ints (aget ^"[[I" dp (inc i)) j)
                     (aget ^ints (aget ^"[[I" dp i) (inc j)))))
        (recur (inc i) j (conj! ops [:del (nth a i)]))

        (< j m)
        (recur i (inc j) (conj! ops [:add (nth b j)]))

        :else
        (persistent! ops)))))

(defn unified-diff
  "Generate a deterministic unified diff string comparing UTF-8 `before` and `after`
  for `rel-path`. Returns `nil` when `before` and `after` are identical."
  [rel-path ^String before ^String after]
  (when-not (= before after)
    (let [a (split-lines-preserving (or before ""))
          b (split-lines-preserving (or after ""))
          ops (diff-ops a b)
          old-count (count a)
          new-count (count b)
          old-start (if (zero? old-count) 0 1)
          new-start (if (zero? new-count) 0 1)
          header (str "--- a/" rel-path "\n"
                      "+++ b/" rel-path "\n"
                      "@@ -" old-start "," old-count " +" new-start "," new-count " @@\n")
          body (str/join "\n"
                         (map (fn [[op line]]
                                (case op
                                  :ctx (str " " line)
                                  :del (str "-" line)
                                  :add (str "+" line)))
                              ops))]
      (str header body "\n"))))
