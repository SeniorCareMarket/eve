(ns eve.heap-growth-race-test
  "An in-process (heap) domain's classes grow while other threads write into them. A heap class grew by replacement —
   a new, larger region, the old one's bytes copied in, the new one published — so a write a thread made into the old
   region after the copy (a bitmap claim, a block's bytes, a count, an atom's root CAS) was lost: the new region never
   saw it. These storms run many threads through a domain whose classes start tiny, so the classes grow again and again
   under them, and check that nothing a thread wrote is lost: every block it was handed is its own (no claim lost, so no
   block handed out twice) and holds what it wrote, and every atom holds every update its thread made."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.atom :as a]
            [eve.slab-io :as slab]
            [eve.deftype-proto.alloc :as alloc]))

(def ^:private tiny {0 2048 1 4096 2 8192 3 16384 4 32768 5 65536})

(defn- run-threads!
  "Run (f k) on N threads at once; the throwables they raised."
  [n f]
  (let [failures (atom [])
        start (java.util.concurrent.CountDownLatch. 1)
        ts (mapv (fn [k] (Thread. ^Runnable (fn []
                                              (.await start)
                                              (try (f k) (catch Throwable t (swap! failures conj t))))))
                 (range n))]
    (doseq [^Thread t ts] (.start t))
    (.countDown start)
    (doseq [^Thread t ts] (.join t))
    @failures))

(deftest a-block-claimed-and-written-while-its-class-grows-is-kept
  (doseq [size [32 200 1000]]
    (testing (str size "-byte blocks")
      (let [sio (alloc/heap-domain-sio! {:capacities tiny})
            n 8
            per 6000
            offs (vec (repeatedly n #(java.util.ArrayList.)))
            failures (run-threads! n (fn [k]
                                       (let [^java.util.ArrayList mine (nth offs k)]
                                         (dotimes [i per]
                                           (let [off (slab/alloc! sio size)]
                                             (slab/write-i32! sio off 0 k)
                                             (slab/write-i32! sio off 4 i)
                                             (slab/write-i32! sio off (- size 4) (+ (* k 1000000) i))
                                             (.add mine off))))))]
        (is (empty? failures) (str "storm failures: " (pr-str (map str (take 3 failures)))))
        (let [all (mapcat seq offs)]
          (is (= (* n per) (count all) (count (distinct all))) "no block was handed out twice")
          (is (every? true?
                      (for [k (range n)
                            [i off] (map-indexed vector (nth offs k))]
                        (and (== k (slab/read-i32 sio off 0))
                             (== i (slab/read-i32 sio off 4))
                             (== (+ (* k 1000000) i) (slab/read-i32 sio off (- size 4))))))
              "every block holds what its thread wrote"))))))

(deftest atoms-swapped-while-their-classes-grow-keep-every-update
  (let [dom (a/atom-domain nil :capacities tiny)
        n 6
        per 1500
        xs (mapv (fn [k] (a/lookup-or-create-mmap-atom! dom (str "storm/x" k) [])) (range n))
        failures (run-threads! n (fn [k] (dotimes [i per] (swap! (nth xs k) conj [k i (str "v" i)]))))]
    (is (empty? failures) (str "storm failures: " (pr-str (map str (take 3 failures)))))
    (is (every? (fn [k] (= (mapv (fn [i] [k i (str "v" i)]) (range per)) @(nth xs k))) (range n))
        "every atom holds every update its thread made, in order")))
