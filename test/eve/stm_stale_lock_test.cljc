(ns eve.stm-stale-lock-test
  "A seated commit lock whose holder died (doc/network-atoms/JOURNAL-AND-NTM.md N6). Measured on the disk tier and the
   network before the fix: a peer killed inside its commit section left its seated locks held forever, and every other
   peer waited on them without end. Now a waiter that watches one holder's lock past *seated-lock-stale-ms* decides the
   holder in the seated clock's record: a holder that claimed its commit point has its writes rolled forward; one that
   did not is refused there, so a claim it makes later fails. These rows seat refs and the clock on host atoms (the
   {:cell :lock :id} seat), so the dead holder is a value written into them; ntm-test's N6 kills a real peer process."
  (:require #?(:cljs [cljs.test :refer [deftest is testing]]
               :default [clojure.test :refer [deftest is testing]])
            [eve.stm :as stm]))

(defn- with-seated-clock
  "f run with the clock seated on the host atom c; the clock and this process's tag restored after"
  [c f]
  (let [tag @@#'stm/proc-tag]
    (try (stm/seat-clock! c) (f)
         (finally (reset! @#'stm/clock-cell nil) (reset! @#'stm/proc-tag tag)))))

(defn- seated [x id lock]
  (stm/make-ref x {:seat {:cell (atom nil) :lock (atom lock) :id id}}))

(defn- cell-of [r] @(:cell r))

(deftest a-dead-holder-that-never-claimed-is-refused
  (let [clock (atom 0)]
    (with-seated-clock clock
      (fn []
        (let [r (seated 1 "r" "dead-h")]
          (binding [stm/*seated-lock-stale-ms* 50]
            (is (= 2 (stm/run-in-transaction (fn [] (stm/alter* r inc [])))) "the waiter takes the lock and commits"))
          (is (= ["dead-h"] (:aborted @clock)) "refused in the clock record: a late claim by it fails")
          (is (= 2 (:value (cell-of r))))
          (is (nil? @(:lock-cell r)) "the lock is free after the commit"))))))

(deftest a-dead-holder-that-claimed-is-rolled-forward-whole
  (let [clock (atom {:point 5 :tx {(pr-str "dead-h") {:cp 5 :writes {"x" 10 "y" 20}}} :aborted []})]
    (with-seated-clock clock
      (fn []
        (let [x (seated 1 "x" "dead-h")
              y (seated 2 "y" "dead-h")]
          (testing "a reader waits out the dead holder's locks and sees its commit whole"
            (binding [stm/*seated-lock-stale-ms* 50]
              (is (= [10 20] (stm/run-in-transaction (fn [] [(stm/deref-ref x) (stm/deref-ref y)]))))))
          (is (= [5 5] [(:point (cell-of x)) (:point (cell-of y))]) "both installed at the holder's point")
          (is (= [nil nil] [@(:lock-cell x) @(:lock-cell y)]))
          (is (= [] (:aborted @clock)) "a holder that claimed is not refused")
          (testing "rolling forward twice installs once"
            (#'stm/roll-forward! x 5 10)
            (is (= 1 (:version (cell-of x))))))))))

(deftest a-holder-refused-before-its-claim-installs-nothing
  ;; a holder slower than the staleness bound is alive: the waiter refused it in the clock record while it held its
  ;; locks, so its claim fails and it retries as a new attempt — the ref moves exactly once
  (let [clock (atom 0)
        refused (atom 0)]
    (with-seated-clock clock
      (fn []
        (let [lock (atom nil)
              r (stm/make-ref 1 {:seat {:cell (atom nil) :lock lock :id "r"}
                                 :validator (fn [_] (when (zero? @refused)
                                                      (swap! refused inc)
                                                      ;; what a waiter's resolution does: the holder (whose id
                                                      ;; the lock holds) refused in the clock record
                                                      (swap! clock (fn [v] {:point (if (map? v) (:point v) v)
                                                                            :tx {} :aborted [@lock]})))
                                               true)})]
          (stm/reset-stats!)
          (is (= 2 (stm/run-in-transaction (fn [] (stm/alter* r inc [])))))
          (is (= 2 (:value (cell-of r))))
          (is (= 1 (get-in (stm/stats) [:retry-causes :lock-taken])) "the refused claim retried once"))))))
