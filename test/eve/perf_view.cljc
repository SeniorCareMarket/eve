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
   :deftype-store-and-read                  a value constructed outside a swap! stored as an atom's root, one field read back"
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
      (fn [a] (reset! a (->PerfGadget (next-i) "g")) (pv-n @a))]]))

(defn run!
  "Every workload (or the ones named), each line printed as it ends; the lines. opts: :budget-ms, :only (a set of
   workload names)."
  ([] (run! {}))
  ([{:keys [budget-ms only]}]
   (let [budget (or budget-ms ps/default-budget-ms)]
     (vec
      (for [[k setup op] (workloads)
            :when (or (nil? only) (contains? only k))]
        (let [[ok? v] (h/attempt (fn []
                                   (let [state (setup)]
                                     (merge {:perf k} (ps/measure (fn [] (op state)) budget)))))
              line (if ok? v {:perf k :error (str (or (ex-message v) v))})]
          (println (pr-str line))
          line))))))
