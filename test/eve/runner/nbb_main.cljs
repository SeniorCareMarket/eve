(ns eve.runner.nbb-main
  "EVE on nbb (ClojureScript on SCI, Node): the shared (.cljc) tests and the
   columnar bench, run from the source tree with the CLJS runner's setup (slab
   allocator, worker id, global atom domain).

     nbb --classpath src:test -m eve.runner.nbb-main test [ns ...]
     nbb --classpath src:test -m eve.runner.nbb-main bench [name n mode]

   Run from eve/: the mmap atoms load EVE's addon (build/Release) from the
   working directory. Exits non-zero on a failure."
  (:require [eve.clock-uuid-test] [eve.associative-transient-test] [cljs.test :as t]
            [eve.deftype-proto.alloc :as alloc]
            [eve.process-slab :as ps]
            [eve.deftype-proto.data :as d]
            [eve.atom :as a]
            [eve.columnar-bench :as cb]
            [eve.portable-surface-test]
            [eve.hamt-util-test]
            [eve.coalesc-align-test]
            [eve.eve-bytes-fixture-test]
            [eve.array-hosts-test]
            [eve.dataset-test]
            [eve.tensor-test]
            [eve.sorted-migration-test]
            [eve.heap-class-growth-cap-test]
            [eve.vec-retire-test]
            [eve.reclaim-test]
            [eve.tally-test]
            [eve.read-region-test]
            [eve.domain-open-test]
            [eve.record-test]
   [eve.deftype.type-id-test]
            [eve.type-io-test]
            [eve.rrb-vector-test]
            [eve.thread-host :as thread-host]
            [eve.thread-host-test]
            [eve.thread-test]
            [eve.thread-meta-test]
            [eve.thread-domain-test]
            [eve.thread-fold-test]
            [eve.thread-fold-group-test]
            [eve.thread-net-test]))

(def shared-tests
  "The test namespaces every host runs as written."
  '[eve.portable-surface-test eve.type-io-test eve.clock-uuid-test eve.associative-transient-test eve.map-entry-test eve.construction-law-test eve.host-bytes-test eve.hamt-util-test eve.coalesc-align-test eve.eve-bytes-fixture-test
    eve.array-hosts-test eve.dataset-test eve.tensor-test eve.sorted-migration-test eve.numeric-tags-test eve.numeric-test eve.edn-test eve.collection-hash-test eve.reference-tag-test eve.big-value-test eve.sorted-coll-test eve.keyring-test eve.int-key-nested-value-test eve.value-buffer-test eve.vec-retire-test eve.reclaim-test eve.tally-test eve.atom-block-test eve.domain-isolation-test eve.domain-open-test eve.heap-class-growth-cap-test
    eve.host-parity-test eve.record-test eve.deftype.type-id-test eve.rrb-vector-test eve.thread-host-test eve.thread-test eve.thread-meta-test eve.thread-domain-test eve.thread-net-test eve.thread-fold-test eve.thread-fold-group-test
    ;; the crypto feature's fast-path rows
    eve.net.crypto-fast-path-test])

(def nbb-tests
  "The test namespaces only nbb runs: a disk domain from this process and from a fresh nbb one (eve.types-js's nbb arm)."
  '[eve.nbb-disk-domain-test])

(defmethod t/report [:cljs.test/default :end-run-tests] [m]
  (println :summary (select-keys m [:test :pass :fail :error]))
  ;; a worker's start, when the run started one (the thread contract's (driving) :spawn-ms: the last worker's)
  (when-let [ms (try (:spawn-ms (thread-host/driving)) (catch :default _ nil))]
    (when (pos? ms) (println :worker-start-ms ms)))
  (js/process.exit (if (t/successful? m) 0 1)))

(defn- run [f]
  (-> (ps/init! :force true)
      (.then (fn [_]
               (set! d/*worker-id* 1)
               (set! a/*global-atom-instance* (a/atom-domain {}))
               (f)))
      (.catch (fn [e]
                (println "ERROR:" (.-message e))
                (println (.-stack e))
                (js/process.exit 2)))))

(defn- next-macrotask [] (js/Promise. (fn [resolve] (js/setTimeout resolve 0))))

(defn- test-vars-of [n]
  (sort-by (fn [v] (:line (meta v))) (filter (fn [v] (:test (meta v))) (vals (ns-interns n)))))

(defn- run-tests-yielding
  "cljs.test's run-tests, one test var at a time with the event loop run between them. Node joins a worker that has
   ended — and releases its isolate — only on its starter's event loop (measured 2026-10-19: four ended workers stayed
   resident, ~75 MB each, ~210 MB with eve loaded, until the main thread yielded), so a suite that starts many threads
   (eve.thread's battery starts ~47) must yield between tests or hold them all. (The shared tests' fixtures are all
   :each: run per var, as before.)"
  [nses]
  (t/set-env! (t/empty-env))
  (-> (reduce (fn [p n]
                (.then p (fn [_]
                           (t/do-report {:type :begin-test-ns :ns n})
                           ;; each var as cljs.test's block, awaited: an async test (cljs.test/async) ends — its
                           ;; assertions and the :once fixtures' :after — before the next var or namespace starts
                           (reduce (fn [p v] (.then p (fn [_]
                                                        (-> (js/Promise.
                                                             (fn [resolve _]
                                                               (t/run-block (concat (t/test-vars-block [v])
                                                                                    [(fn [] (resolve nil))]))))
                                                            (.then (fn [_] (next-macrotask)))))))
                                   (js/Promise.resolve nil) (test-vars-of n)))))
              (js/Promise.resolve nil) nses)
      (.then (fn [_] (t/report (assoc (:report-counters (t/get-current-env)) :type :end-run-tests))))))

(defn -main [& [cmd & args]]
  (case cmd
    "test"  (run (fn []
                   (let [nses (if (seq args) (map symbol args) (concat shared-tests nbb-tests))]
                     ;; load each (nbb's require is asynchronous), one at a time
                     (-> (reduce (fn [p n] (.then p (fn [_] (require n))))
                                 (js/Promise.resolve nil) nses)
                         (.then (fn [_] (run-tests-yielding nses)))))))
    "bench" (run #(let [[bench n mode] args
                        fails (if bench
                                (cb/run-one! bench (js/parseInt n) (keyword mode))
                                (cb/run-all!))]
                    (js/process.exit (if (pos? fails) 1 0))))
    "perf"  (run (fn [] (.then (require 'eve.perf-suite)
                               (fn [_] ((resolve 'eve.perf-suite/run!) {:budget-ms (some-> (first args) read-string)})
                                 (js/process.exit 0)))))
    "perf-view"  (run (fn [] (.then (require 'eve.perf-view)
                               (fn [_] ((resolve 'eve.perf-view/run!) {:budget-ms (some-> (first args) read-string)})
                                 (js/process.exit 0)))))
    (do (println "usage: -m eve.runner.nbb-main test [ns ...] | bench [name n mode]")
        (js/process.exit 2))))
