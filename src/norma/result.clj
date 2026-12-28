(ns norma.result
  "Pure zero-dependency errors-as-values result envelope.

  Success values have the shape `{:ok true :value v}`.
  Failure values have the shape `{:ok false :errors [{:code :message :path :span?}]}`.")

(set! *warn-on-reflection* true)

(defn ok
  "Wrap `value` in a success result envelope."
  [value]
  {:ok true
   :value value})

(defn ok?
  "Return true when `result` is a success envelope."
  [result]
  (and (map? result) (true? (:ok result))))

(defn err?
  "Return true when `result` is a failure envelope."
  [result]
  (and (map? result) (false? (:ok result))))

(defn error
  "Construct a normalized error map `{:code :message :path :span?}`."
  ([m]
   (let [base {:code (:code m)
               :message (:message m)
               :path (vec (or (:path m) []))}
         extras (dissoc m :code :message :path :span)]
     (cond-> (merge extras base)
       (some? (:span m)) (assoc :span (:span m)))))
  ([code message]
   (error code message [] nil))
  ([code message path]
   (error code message path nil))
  ([code message path span]
   (cond-> {:code code
            :message message
            :path (vec (or path []))}
     (some? span) (assoc :span span))))

(defn errors
  "Wrap a collection of error maps in a failure result envelope."
  [errs]
  {:ok false
   :errors (mapv error errs)})

(defn err
  "Wrap a single error (as a map or positional fields) in a failure result envelope."
  ([e]
   (if (map? e)
     (errors [e])
     (errors e)))
  ([code message]
   (errors [(error code message)]))
  ([code message path]
   (errors [(error code message path)]))
  ([code message path span]
   (errors [(error code message path span)])))

(defn map-ok
  "Apply `f` to the value inside `result` when ok; otherwise return `result` unchanged."
  [result f]
  (if (ok? result)
    (ok (f (:value result)))
    result))

(defn bind
  "Chain `f` (returning a result envelope) over `result` when ok; otherwise short-circuit."
  [result f]
  (if (ok? result)
    (f (:value result))
    result))

(defmacro let-ok
  "Short-circuiting monadic `let` over result envelopes.

  Each binding expression must evaluate to a result envelope; the body must
  return a result envelope."
  [bindings & body]
  (when-not (vector? bindings)
    (throw (IllegalArgumentException. "let-ok requires a vector of bindings")))
  (when-not (even? (count bindings))
    (throw (IllegalArgumentException. "let-ok requires an even number of binding forms")))
  (if (empty? bindings)
    `(do ~@body)
    (let [[sym expr & more] bindings]
      `(bind ~expr (fn [~sym] (let-ok ~(vec more) ~@body))))))

(defn collect
  "Collect a sequence of result envelopes into a single result.

  When all results succeed, returns `(ok [v1 v2 ...])`.
  When one or more results fail, accumulates all errors in order."
  [results]
  (let [rs (vec results)
        errs (into [] (comp (filter err?) (mapcat :errors)) rs)]
    (if (seq errs)
      {:ok false
       :errors errs}
      (ok (mapv :value rs)))))

(defn map-error-path
  "Prepend `prefix` (a path segment or sequence of segments) to every error `:path` in `result`."
  [result prefix]
  (if (err? result)
    (let [segments (if (sequential? prefix) (vec prefix) [prefix])]
      (update result :errors
              (fn [errs]
                (mapv (fn [e]
                        (update e :path #(into segments %)))
                      errs))))
    result))
