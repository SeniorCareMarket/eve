(ns eve.guard-test
  "PROTOTYPE (jvm-heap-grade step 2): the automatic read guard's contract."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.alpha :as e]
            [eve.atom :as ea]
            [eve.guard :as g]
            [eve.mem :as mem]
            [eve.deftype-proto.data :as d]))

(defn- slot-ptr [a]
  ;; the root pointer where the atom keeps it (a slot's word, or its block's: FORMAT-DECISIONS §13)
  (second (ea/version a)))

(def src (into {} (map (fn [i] [(keyword (str "k" i)) {:id i :name (str "n" i) :tags [i (inc i)]}]) (range 50))))

(deftest guard-reads-in-place
  (let [a (e/atom src)]
    (testing "deref inside the extent answers the lazy root at the atom's own pointer"
      (is (g/with-guard (instance? eve.guard.LazyMap @a)))
      (is (= (slot-ptr a) (g/with-guard (d/-root-header-off @a))))
      (is (g/with-guard (identical? (d/-eve-sio @a) (ea/atom-sio a)))))
    (testing "scalar and subtree access"
      (is (= "n3" (g/with-guard (get-in @a [:k3 :name]))))
      (is (= 4 (g/with-guard (nth (:tags (get @a :k3)) 1))))
      (is (= 50 (g/with-guard (count @a))))
      (is (g/with-guard (= (get @a :k3) {:id 3 :name "n3" :tags [3 4]}))))
    (testing "materialize is the explicit materialization point"
      (is (= (get src :k3) (g/with-guard (g/materialize (get @a :k3))))))
    (testing "outside any extent, deref is unchanged (plain data)"
      (is (= src @a)))))

(deftest guard-validity
  (let [a (e/atom src)]
    (testing "use after the extent closes throws"
      (let [x (g/with-guard (get @a :k3))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"after its guard extent closed" (get x :id))))
      (let [r (g/with-guard @a)]
        (is (thrown? clojure.lang.ExceptionInfo (count r)))))
    (testing "a nested extent's values die with it; the outer's live on"
      (is (= [5 :closed]
             (g/with-guard
               (let [x (get @a :k5) y (g/with-guard (get @a :k6))]
                 [(:id x) (try (:id y) (catch clojure.lang.ExceptionInfo _ :closed))])))))
    (testing "read-only"
      (is (thrown? UnsupportedOperationException (g/with-guard (assoc @a :x 1)))))
    (testing "pins released at close (the extent's thread pins; derefs outside
              it answer views, whose pins the GC ends: :eve.atom/views)"
      (g/with-guard (get @a :k1))
      (is (empty? (dissoc @(:pins (ea/-domain-state a)) :eve.atom/views))))))

(deftest same-domain-and-foreign-stores
  ;; c in a domain of its own (atom-domain): every in-process atom made by e/atom, named or not, is one default heap
  ;; domain's since FORMAT-DECISIONS §13, so a named one is no longer foreign to a
  (let [a (e/atom src) b (e/atom {}) c (ea/lookup-or-create-mmap-atom! (ea/atom-domain nil) "guard-test/other" {})]
    (testing "a same-domain store through the guard keeps the source pointer"
      (let [p (e/$ (d/-root-header-off (get @a :k7)))]
        (g/with-guard (swap! b (fn [_] (get @a :k7))))
        (is (= p (slot-ptr b)))
        (is (= (get src :k7) @b))))
    (testing "a foreign store throws by default and copies under :copy"
      (is (thrown? clojure.lang.ExceptionInfo (g/with-guard (swap! c (fn [_] (get @a :k7))))))
      (ea/set-foreign-policy! c :copy)
      (g/with-guard (swap! c (fn [_] (get @a :k7))))
      (is (= (get src :k7) @c)))))
