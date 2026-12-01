(ns ^{:isolated true} eve.set-test
  "Unit tests for EVE persistent set.
   NOTE: Requires slab allocator to be initialized before running."
  (:require
   [cljs.test :refer-macros [deftest testing is]]
   [eve.alpha :as e]
   [eve.set :as ss]
   [eve.view :as view]))

;; The kind of a value is decided by where it is constructed (John, 2026-12-01): outside a transaction a constructor
;; answers the set's view over the values given; inside a swap! it answers the persistent kind, in the swap's domain. A set reads the same in both, so each
;; test's body runs in both places. (Before the flat and view kinds a constructor outside a swap! built in a
;; process-wide slab, and these tests were written for that; then it threw.)
(defn- in-both [body]
  (testing "outside a transaction"
    (body))
  (testing "inside a swap!"
    (let [a (e/atom nil)]
      (is (= :done (swap! a (fn [_] (body) :done)))))))

(deftest the-kind-is-decided-by-where
  (testing "outside a transaction: the view, which owns no Eve memory"
    (let [s (ss/hash-set 1 2)]
      (is (view/view? s))
      (is (not (e/persistent? s)))
      (is (view/view? (conj s 3)))
      (is (= #{1 2} s))))
  (testing "inside a swap!: the persistent kind; stored, it reads back as the value"
    (let [a (e/atom nil)
          seen (volatile! nil)]
      (swap! a (fn [_] (let [s (ss/hash-set 1 2)]
                         (vreset! seen [(e/persistent? s) (view/view? s)])
                         s)))
      (is (= [true false] @seen))
      (is (= #{1 2} @a))))
  (testing "a view made outside becomes persistent where it is stored"
    (let [a (e/atom nil)
          seen (volatile! nil)
          s (ss/hash-set 1 2 3)]
      (swap! a (fn [_] s))
      (swap! a (fn [cur] (vreset! seen (e/persistent? cur)) cur))
      (is (true? @seen))
      (is (= #{1 2 3} @a)))))

(deftest empty-set-test
  (in-both
   (fn []
      (testing "Empty set"
        (let [s (ss/empty-hash-set)]
          (is (= 0 (count s)))
          (is (nil? (seq s))))))))

(deftest conj-test
  (in-both
   (fn []
      (testing "Conj single element"
        (let [s (conj (ss/empty-hash-set) 42)]
          (is (= 1 (count s)))
          (is (contains? s 42))))

      (testing "Conj multiple elements"
        (let [s (-> (ss/empty-hash-set)
                    (conj 1) (conj 2) (conj 3))]
          (is (= 3 (count s)))
          (is (contains? s 1))
          (is (contains? s 2))
          (is (contains? s 3))))

      (testing "Conj duplicate"
        (let [s (-> (ss/empty-hash-set) (conj 1) (conj 1))]
          (is (= 1 (count s))))))))

(deftest disj-test
  (in-both
   (fn []
      (testing "Disj existing element"
        (let [s (-> (ss/empty-hash-set) (conj 1) (conj 2) (conj 3))
              s2 (disj s 2)]
          (is (= 2 (count s2)))
          (is (contains? s2 1))
          (is (not (contains? s2 2)))
          (is (contains? s2 3))))

      (testing "Disj non-existing element"
        (let [s (-> (ss/empty-hash-set) (conj 1))
              s2 (disj s 99)]
          (is (= 1 (count s2))))))))

(deftest hash-set-constructor-test
  (in-both
   (fn []
      (testing "hash-set from values"
        (let [s (into (ss/hash-set) [1 2 3 4 5])]
          (is (= 5 (count s)))
          (doseq [i (range 1 6)]
            (is (contains? s i))))))))

(deftest seq-test
  (in-both
   (fn []
      (testing "Seq over set"
        (let [s (into (ss/hash-set) [1 2 3])
              elems (set (seq s))]
          (is (= #{1 2 3} elems)))))))

(deftest reduce-test
  (in-both
   (fn []
      (testing "Reduce set"
        (let [s (into (ss/hash-set) [1 2 3 4 5])
              total (reduce + s)]
          (is (= 15 total)))))))

(deftest type-tests
  (in-both
   (fn []
      (testing "String values"
        (let [s (into (ss/hash-set) ["hello" "world"])]
          (is (= 2 (count s)))
          (is (contains? s "hello"))
          (is (contains? s "world"))))

      (testing "Keyword values"
        (let [s (into (ss/hash-set) [:a :b :c])]
          (is (= 3 (count s)))
          (is (contains? s :a))))

      (testing "Mixed types"
        (let [s (into (ss/hash-set) [42 "hello" :key])]
          (is (= 3 (count s)))
          (is (contains? s 42))
          (is (contains? s "hello"))
          (is (contains? s :key)))))))

(deftest equality-test
  (in-both
   (fn []
      (testing "Equal sets"
        (let [s1 (into (ss/hash-set) [1 2 3])
              s2 (into (ss/hash-set) [3 2 1])]
          (is (= s1 s2))))

      (testing "Not-equal sets"
        (let [s1 (into (ss/hash-set) [1 2])
              s2 (into (ss/hash-set) [1 3])]
          (is (not= s1 s2)))))))

(deftest scale-test
  (in-both
   (fn []
      (testing "100 elements"
        (let [s (into (ss/empty-hash-set) (range 100))]
          (is (= 100 (count s)))
          (doseq [i (range 100)]
            (is (contains? s i))))))))

(deftest transient-test
  ;; a transient edits in place, so it belongs to a transaction: the persistent kind's. A view is read, or built
  ;; from (conj, into); it offers no transient, as the view a read out of an atom answers does not.
  (testing "inside a swap!: an eve set's transient — conj!, disj!, persistent!"
    (let [a (e/atom nil)]
      (is (= :done (swap! a (fn [_]
                              (let [s (ss/hash-set 1 2 3)
                                    p (-> (transient s) (conj! 4) (disj! 1) (persistent!))]
                                (is (= #{2 3 4} p))
                                (is (= #{1 2 3} s)))
                              :done))))))
  (in-both
   (fn []
     (testing "into an eve set"
       (let [s (ss/hash-set 1 2 3)]
         (is (= #{1 2 3 5} (into s [5])))
         (is (= #{1 2 3} s)))))))

(deftest reduce-without-init-test
  (in-both
   (fn []
      (testing "reduce without an init over an eve set"
        (is (= 6 (reduce + (ss/hash-set 1 2 3))))
        (is (= 0 (reduce + (ss/empty-hash-set))))))))
