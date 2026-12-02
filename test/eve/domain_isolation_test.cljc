(ns eve.domain-isolation-test
  "No pointer leaks between in-process domains (FORMAT-DECISIONS §13), on every host — including ClojureScript, whose
   in-process domains share the one module slab, so a block's slab cannot say which domain it is in. A value of domain
   A stored in domain B is B's own copy, never A's blocks: each domain frees by its own count queue under its own
   readers' pins, so a block two domains shared could be freed by one under a reader of the other."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.atom :as ea]
            [eve.host :refer [swap! reset!]]
            ;; clojerl: its core has no volatile! (eve.host's is a process value), and a fn's return hint resolves in
            ;; its caller's namespace
            #?(:clje [eve.host :refer [volatile! long double bytes shorts ints longs floats doubles objects booleans]])
            [eve.deftype-proto.data :as d]))

(deftest a-read-of-another-domain-stored-here-is-a-copy
  (let [da (ea/atom-domain nil)
        db (ea/atom-domain nil)
        a (ea/lookup-or-create-mmap-atom! da "iso/a" {:m [1 2 3]})
        b (ea/lookup-or-create-mmap-atom! db "iso/b" nil)
        a-vec (volatile! nil)]
    (swap! a (fn [m] (vreset! a-vec (d/-root-header-off (:m m))) m))
    (reset! b (:m @a))
    (is (= [1 2 3] @b))
    (is (not= @a-vec (second (ea/version b))) "b's root is its own copy, not a's vector")))

(deftest a-persistent-value-of-another-domain-is-refused-here
  (let [da (ea/atom-domain nil)
        db (ea/atom-domain nil)
        a (ea/lookup-or-create-mmap-atom! da "iso/a2" {:m [1 2 3]})
        b (ea/lookup-or-create-mmap-atom! db "iso/b2" nil)]
    (testing "inside a's swap, a's persistent vector stored into b"
      (is (thrown? #?(:cljs js/Error :lpy python/Exception :default Exception)
                   (swap! a (fn [m] (reset! b (:m m)) m)))
          "refused, as a value allocated in a different slab domain is"))
    (is (nil? @b))))
