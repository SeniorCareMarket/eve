(ns ^{:isolated true} eve.list-test
  "Unit tests for EVE persistent list.
   NOTE: Requires slab allocator to be initialized before running."
  (:require
   [cljs.test :refer-macros [deftest testing is]]
   [eve.alpha :as e]
   [eve.list :as sl]))

;; The kind of a value is decided by where it is constructed (John, 2026-12-01): outside a transaction a constructor
;; answers the values given as a host list (a list has no view type yet); inside a swap! it answers the persistent kind, in the swap's domain. A list reads the same in both, so each
;; test's body runs in both places. (Before the flat and view kinds a constructor outside a swap! built in a
;; process-wide slab, and these tests were written for that; then it threw.)
(defn- in-both [body]
  (testing "outside a transaction"
    (body))
  (testing "inside a swap!"
    (let [a (e/atom nil)]
      (is (= :done (swap! a (fn [_] (body) :done)))))))

(deftest the-kind-is-decided-by-where
  (testing "outside a transaction: the values given, which own no Eve memory"
    (let [l (sl/sab-list [1 2 3])]
      (is (not (e/persistent? l)))
      (is (= '(1 2 3) l))))
  (testing "inside a swap!: the persistent kind"
    (let [a (e/atom nil)
          seen (volatile! nil)]
      (swap! a (fn [_] (let [l (sl/sab-list [1 2 3])]
                         (vreset! seen (e/persistent? l))
                         :done)))
      (is (true? @seen)))))

(deftest empty-list-test
  (in-both
   (fn []
      (testing "Empty list"
        (let [l (sl/empty-sab-list)]
          (is (= 0 (count l)))
          (is (nil? (seq l))))))))

(deftest conj-test
  (in-both
   (fn []
      (testing "Conj single element"
        (let [l (conj (sl/empty-sab-list) 42)]
          (is (= 1 (count l)))
          (is (= 42 (first l)))))

      (testing "Conj multiple elements (stack order)"
        (let [l (-> (sl/empty-sab-list)
                    (conj 1) (conj 2) (conj 3))]
          (is (= 3 (count l)))
          (is (= 3 (first l)))  ;; Last conj'd is first
          (is (= 2 (first (rest l)))))))))

(deftest sab-list-constructor-test
  (in-both
   (fn []
      (testing "sab-list preserves order"
        (let [l (sl/sab-list [1 2 3])]
          (is (= 3 (count l)))
          (is (= 1 (first l)))
          (is (= 2 (first (rest l)))))))))

(deftest pop-test
  (in-both
   (fn []
      (testing "Pop from list"
        (let [l (sl/sab-list [1 2 3])
              l2 (pop l)]
          (is (= 2 (count l2)))
          (is (= 2 (first l2))))))))

(deftest peek-test
  (in-both
   (fn []
      (testing "Peek"
        (let [l (sl/sab-list [1 2 3])]
          (is (= 1 (peek l))))))))

(deftest seq-test
  (in-both
   (fn []
      (testing "Seq over list"
        (let [l (sl/sab-list [10 20 30])
              result (vec (map identity l))]
          (is (= [10 20 30] result)))))))

(deftest reduce-test
  (in-both
   (fn []
      (testing "Reduce list"
        (let [l (sl/sab-list [1 2 3 4 5])
              total (reduce + l)]
          (is (= 15 total))))

      (testing "Reduce with init"
        (let [l (sl/sab-list [1 2 3])
              total (reduce + 100 l)]
          (is (= 106 total)))))))

(deftest type-tests
  (in-both
   (fn []
      (testing "String values"
        (let [l (sl/sab-list ["hello" "world"])]
          (is (= "hello" (first l)))
          (is (= "world" (first (rest l))))))

      (testing "Keyword values"
        (let [l (sl/sab-list [:a :b :c])]
          (is (= :a (first l)))))

      (testing "Mixed types"
        (let [l (sl/sab-list [42 "hello" :key true nil 3.14])]
          (is (= 42 (first l))))))))

(deftest equality-test
  (in-both
   (fn []
      (testing "Equal lists"
        (let [l1 (sl/sab-list [1 2 3])
              l2 (sl/sab-list [1 2 3])]
          (is (= l1 l2))))

      (testing "Not-equal lists"
        (let [l1 (sl/sab-list [1 2 3])
              l2 (sl/sab-list [1 2 4])]
          (is (not= l1 l2)))))))

(deftest scale-test
  (in-both
   (fn []
      (testing "100 elements"
        (let [l (sl/sab-list (range 100))]
          (is (= 100 (count l)))
          (is (= 0 (first l))))))))
