(ns eve.perf-view
  "The view's workloads (John, 2026-12-01: outside a swap! an eve-deftype is its VIEW; inside one it is persistent; at
   an IO edge it is flat), in eve.perf-suite's form — the same doubling loop, one EDN line a workload, written once over
   eve's public API. Kept beside the suite, not in it: a host that cannot define an eve-deftype would lose the whole
   suite to this file's two types.

   :deftype-construct-outside-swap          a two-field type constructed outside a swap!
   :deftype-construct-nested-outside-swap   a four-field type holding another, constructed outside a swap!
   :deftype-primitive-field-read            a primitive field of a value read out of an atom
   :deftype-serialized-field-read           a serialized field of the same
   :deftype-reference-field-read            a reference field (another eve type) of the same
   :deftype-field-of-reference-read         a field of that referenced value
   :deftype-store-and-read                  a value constructed outside a swap! stored as an atom's root, one field read back

   The collection rows (the transducer path between an atom and an IO edge): each op derefs the atom afresh — a new
   read, a new view — and consumes it, so a cached packed copy from an earlier op is never what is timed.

   :view-vec-reduce                         (reduce + 0 v), v a 1,000-long vector read out of an atom
   :view-vec-transduce                      (transduce (comp (map inc) (filter even?)) + 0 v), the same v
   :view-vec-reduced-first                  (reduce (fn [_ x] (reduced x)) nil v): early termination, the same v
   :view-map-reduce-kv                      (reduce-kv (fn [a k x] (+ a x)) 0 m), m a 1,000-entry long->long map
   :view-map-into                           (into {} (filter (fn [e] (even? (key e)))) m), the same m
   :view-vec-deftype-reduce                 the sum of a primitive field over a 100-PerfGadget vector read out of an atom
   :view-store-read-deftype                 (reset! a @a), a's root a PerfWidget holding a PerfGadget: a read stored back
                                            into its own domain
   :view-store-read-map                     (reset! a @a), a's root a 1,000-entry long->long map"
  (:refer-clojure :exclude [swap! reset! run!])
  (:require [eve.alpha :as e]
            [eve.deftype :as edt]
            [eve.host :refer [swap! reset!]]
            [eve.perf-suite :as ps]
            [eve.thread-host :as h]))

(defprotocol IPerfView
  (pv-n [this])
  (pv-part [this])
  (pv-label [this]))

(edt/deftype PerfGadget [^:int32 k note]
  IPerfView
  (pv-n [_] k)
  (pv-part [_] nil)
  (pv-label [_] note))

;; no ^:float64 field: basilisp cannot expand one (MEASURED 2026-12-01, basilisp 0.5.1 on unmodified eve: the read's
;; Double/longBitsToDouble fails macroexpansion), and the workloads are the same types on every host
(edt/deftype PerfWidget [^:int32 n ^:int32 m label ^:PerfGadget part]
  IPerfView
  (pv-n [_] n)
  (pv-part [_] part)
  (pv-label [_] label))

(defn- held
  "A PerfWidget stored in an atom and read out of it, outside a swap!."
  [id]
  (let [a (e/atom id nil)]
    (swap! a (fn [_] (->PerfWidget 3 4 "three" (->PerfGadget 10 "g1"))))
    @a))

(defn- held-coll
  "coll stored in an atom; the atom (each op derefs it: a fresh read)."
  [id coll]
  (let [a (e/atom id nil)]
    (reset! a coll)
    a))

(defn workloads []
  (let [i (atom 0)
        next-i (fn [] (clojure.core/swap! i inc))]
    [[:deftype-construct-outside-swap
      (fn [] nil)
      (fn [_] (->PerfGadget (next-i) "g"))]
     [:deftype-construct-nested-outside-swap
      (fn [] (->PerfGadget 10 "g1"))
      (fn [g] (->PerfWidget (next-i) 4 "one" g))]
     [:deftype-primitive-field-read
      (fn [] (held ::pv-prim))
      (fn [w] (pv-n w))]
     [:deftype-serialized-field-read
      (fn [] (held ::pv-ser))
      (fn [w] (pv-label w))]
     [:deftype-reference-field-read
      (fn [] (held ::pv-ref))
      (fn [w] (pv-part w))]
     [:deftype-field-of-reference-read
      (fn [] (held ::pv-ref-field))
      (fn [w] (pv-n (pv-part w)))]
     [:deftype-store-and-read
      (fn [] (e/atom ::pv-store nil))
      (fn [a] (reset! a (->PerfGadget (next-i) "g")) (pv-n @a))]
     [:view-vec-reduce
      (fn [] (held-coll ::pv-vec (vec (range 1000))))
      (fn [a] (reduce + 0 @a))]
     [:view-vec-transduce
      (fn [] (held-coll ::pv-vec-xf (vec (range 1000))))
      (fn [a] (transduce (comp (map inc) (filter even?)) + 0 @a))]
     [:view-vec-reduced-first
      (fn [] (held-coll ::pv-vec-first (vec (range 1000))))
      (fn [a] (reduce (fn [_ x] (reduced x)) nil @a))]
     [:view-map-reduce-kv
      (fn [] (held-coll ::pv-map (into {} (map (fn [k] [k k])) (range 1000))))
      (fn [a] (reduce-kv (fn [acc _ x] (+ acc x)) 0 @a))]
     [:view-map-into
      (fn [] (held-coll ::pv-map-into (into {} (map (fn [k] [k k])) (range 1000))))
      (fn [a] (into {} (filter (fn [en] (even? (key en)))) @a))]
     [:view-store-read-deftype
      (fn [] (let [a (e/atom ::pv-store-read nil)] (reset! a (->PerfWidget 3 4 "three" (->PerfGadget 10 "g1"))) a))
      (fn [a] (reset! a @a))]
     [:view-store-read-map
      (fn [] (held-coll ::pv-store-read-map (into {} (map (fn [k] [k k])) (range 1000))))
      (fn [a] (reset! a @a))]
     [:view-vec-deftype-reduce
      (fn [] (held-coll ::pv-vec-dt (mapv (fn [i] (->PerfGadget i "g")) (range 100))))
      (fn [a] (reduce (fn [acc g] (+ acc (pv-n g))) 0 @a))]]))

(defn- bytes-per-op
  "Bytes allocated per op by this thread over n ops, where alloc-fn (no args -> this thread's allocated bytes so far,
   the JVM's ThreadMXBean) is given; nil elsewhere."
  [alloc-fn op n]
  (when alloc-fn
    (let [b0 (alloc-fn)]
      (dotimes [_ n] (op))
      (quot (- (alloc-fn) b0) n))))

(defn run!
  "Every workload (or the ones named), each line printed as it ends; the lines. opts: :budget-ms, :only (a set of
   workload names), :alloc-fn (no args -> this thread's allocated bytes so far: each line gains :bytes-per-op over 1,000
   ops)."
  ([] (run! {}))
  ([{:keys [budget-ms only alloc-fn]}]
   (let [budget (or budget-ms ps/default-budget-ms)]
     (vec
      (for [[k setup op] (workloads)
            :when (or (nil? only) (contains? only k))]
        (let [[ok? v] (h/attempt (fn []
                                   (let [state (setup)
                                         line (merge {:perf k} (ps/measure (fn [] (op state)) budget))
                                         b (bytes-per-op alloc-fn (fn [] (op state)) 1000)]
                                     (cond-> line b (assoc :bytes-per-op b)))))
              line (if ok? v {:perf k :error (str (or (ex-message v) v))})]
          (println (pr-str line))
          line))))))
