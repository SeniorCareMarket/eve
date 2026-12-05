(ns eve.net.lazy-test
  "THE NETWORK TIER (eve.net.lazy; U7, U8 and U9 of the network-atoms port plan) against the in-process broker and
   store (eve.net.stand-in), counting what reaches the store: every GET is a line of the stand-in's log, every batch a
   presign call of mode read.

     U7  deref fetches the snapshot alone; (get m k) and (nth v i) fetch exactly their path (siblings 1, no lookahead):
         a chain of blocks from the entry's root, each a child of the one before, ending at the value's block.
     U8  one miss is one batch: the missed block first, then every sibling its parent names that the tier lacks, up
         to 32 keys.
     U9  nth across a 1,000-element vector issues about n/32 batches, each fetching chunks ahead of the one read."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [eve.net.atom :as a]
            [eve.net.lazy :as lazy]
            [eve.net.codec :as codec]
            [eve.net.bytes :as b]
            [eve.net.stand-in :refer [stand-in]]))

(def ^:private cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k" :layout :tree})

(defn- setup
  "[a writer handle, the stand-in, the platform] over a fresh broker and store; `reading` an atom the platform tags
   each request with (the index a test is reading)"
  [reading]
  (let [s (stand-in {})
        req (:request s)
        p {:request (fn [q] (swap! (:log s) conj [:reading @reading]) (req q))
           :sleep (fn [_]) :now-ms (fn [] 1700000000000) :seed 42}
        ra (a/remote-atom cfg p)]
    (req {:method "POST" :url (str (:endpoint cfg) "/v1/domains/d1/atoms/a1/create")
          :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
    [ra s p]))

(defn- hex64? [x] (and (string? x) (= 64 (count x))))
(defn- gets "the store GETs logged, in order" [log] (vec (keep (fn [[m k]] (when (and (= "GET" m) (hex64? k)) k)) log)))
(defn- read-batches
  "the presign calls of mode read logged, in order: {:keys [k …] :reading i}"
  [log]
  (loop [xs log reading nil out []]
    (if-let [[m u body :as e] (first xs)]
      (cond (= :reading m) (recur (rest xs) u out)
            (and (= "POST" m) (string? u) (str/ends-with? u "/presign") (= "read" (get body "mode")))
            (recur (rest xs) reading (conj out {:keys (get body "keys") :reading reading}))
            :else (recur (rest xs) reading out))
      out)))

(defn- band-key [v] (b/hex (first (codec/band-of v))))

(defn- chain?
  "do the keys ks form one path: each a block the one before names (eve.net.codec/child-keys of its image)"
  [store ks]
  (every? (fn [[x y]] (some #{y} (codec/child-keys (vec (get store x))))) (partition 2 1 ks)))

(def ^:private users (into {} (map (fn [i] [(str "u" i) (str "name-" i)])) (range 1000)))
(def ^:private value
  (into {:users users} (map (fn [i] [(keyword (str "k" i)) {:n i :s (str "v" i)}])) (range 100)))

(deftest u7-deref-fetches-the-root-get-fetches-its-path
  (let [reading (atom nil)
        [w s p] (setup reading)]
    (a/reset! w value)
    (let [store @(:store s)
          r (a/remote-atom (assoc cfg :siblings 1 :ahead 0) p)]
      (reset! (:log s) [])
      (let [v (a/deref r)]
        (testing "deref of a 101-entry map fetches the snapshot alone (the broker's deref carries it): 0 GETs"
          (is (= [] (gets @(:log s))))
          (is (= [] (read-batches @(:log s))))
          (is (= 101 (count v)))
          (is (lazy/lazy? (:users v)) "a tree entry is a lazy collection"))
        (testing "(get users k) fetches exactly its path: the entry's root, the nodes k's hash names, the value's block"
          (reset! (:log s) [])
          (is (= "name-500" (get (:users v) "u500")))
          (let [ks (gets @(:log s))
                total (count (codec/child-keys (vec (get store (lazy/root-key (:users v))))))]
            (println "U7 (get users \"u500\"):" (count ks) "GETs," (count (read-batches @(:log s))) "batches; the tree holds"
                     (count (:blocks (codec/encode users))) "blocks")
            (is (= (lazy/root-key (:users v)) (first ks)) "the walk starts at the entry's root block")
            (is (chain? store ks) "each block fetched is a child of the one before")
            (is (= (band-key "name-500") (peek ks)) "and ends at the value's block")
            (is (= (count ks) (count (distinct ks))))
            (is (<= 3 (count ks) 6))
            (is (= 1 total))
            (is (< 100 (count (:blocks (codec/encode users)))) "out of a tree of many blocks")))
        (testing "a second get through the same nodes fetches only what it lacks"
          (reset! (:log s) [])
          (is (= "name-501" (get (:users v) "u501")))
          (is (<= (count (gets @(:log s))) 3)))
        (testing "a missing key fetches its path and answers nil; get-in on a small entry: root, node, string"
          (is (nil? (get (:users v) "nobody")))
          (reset! (:log s) [])
          (is (= "v7" (get-in v [:k7 :s])))
          (is (= 3 (count (gets @(:log s)))))
          (is (chain? store (gets @(:log s)))))
        (testing "count, contains?, seq and = read the tree"
          (is (= 1000 (count (:users v))))
          (is (contains? (:users v) "u999"))
          (is (not (contains? (:users v) "u1000")))
          (is (= users (into {} (seq (:users v)))))
          (is (= value (lazy/realize v)))
          (is (= users (:users v))))))))

(deftest u7-nth-fetches-its-path
  (let [reading (atom nil)
        [w s p] (setup reading)
        xs (vec (map (fn [i] (str "message " i)) (range 1000)))]
    (a/reset! w {:msgs xs})
    (let [store @(:store s)
          r (a/remote-atom (assoc cfg :siblings 1 :ahead 0) p)
          v (a/deref r)]
      (reset! (:log s) [])
      (is (= "message 500" (nth (:msgs v) 500)))
      (let [ks (gets @(:log s))]
        (println "U7 (nth msgs 500):" (count ks) "GETs")
        (is (= (lazy/root-key (:msgs v)) (first ks)))
        (is (chain? store ks))
        (is (= (band-key "message 500") (peek ks)))
        (is (= 4 (count ks)) "root, trie node, leaf, element")))))

(deftest u8-a-miss-fetches-its-unresolved-siblings-in-one-batch
  (let [reading (atom nil)
        [w s p] (setup reading)]
    (a/reset! w value)
    (let [store @(:store s)
          r (a/remote-atom (assoc cfg :ahead 0) p)
          v (a/deref r)
          parent-of (fn [k held]
                      ;; the block that names k among the held ones, or the snapshot (its tree roots)
                      (or (some (fn [x] (when (some #{k} (codec/child-keys (vec (get store x)))) x)) held) :snapshot))
          roots (set (keep (fn [[_ x]] (when (lazy/lazy? x) (lazy/root-key x))) v))]
      (reset! (:log s) [])
      (is (= "name-500" (get (:users v) "u500")))
      (let [bs (read-batches @(:log s))
            gs (gets @(:log s))]
        (println "U8 (get users \"u500\"):" (count gs) "GETs in" (count bs) "batches of" (mapv (comp count :keys) bs))
        (is (= (count gs) (reduce + (map (comp count :keys) bs))) "every GET is one batch's")
        (is (every? (fn [bt] (<= 1 (count (:keys bt)) 32)) bs) "at most 32 keys a batch")
        (testing "each batch: the missed block first, then exactly the unresolved siblings its parent names (cap 32)"
          (loop [bs bs held #{}]
            (when-let [bt (first bs)]
              (let [[k & more] (:keys bt)
                    parent (parent-of k held)
                    sibs (if (= :snapshot parent) roots (set (codec/child-keys (vec (get store parent)))))
                    want (remove (fn [x] (or (= x k) (contains? held x))) sibs)]
                (is (contains? sibs k))
                (is (= (set more) (set (take 31 (filter (set more) want))))
                    "no key outside the parent's children")
                (is (= (count more) (min 31 (count want))) "every unresolved sibling, up to 32 keys")
                (recur (rest bs) (into held (:keys bt)))))))
        (testing "a sibling lookup after it finds its blocks in hand: fewer batches"
          (reset! (:log s) [])
          (is (= "name-17" (get (:users v) "u17")))
          (let [bs2 (read-batches @(:log s))]
            (println "U8 then (get users \"u17\"):" (count (gets @(:log s))) "GETs in" (count bs2) "batches")
            (is (< (count bs2) (count bs)))))))))

(defn- chunk-of [i] (quot i 32))

(defn- ahead-report
  "{:batches n :late [batch …]}: every read batch, and the ones that fetched an element block of the chunk being read
   (or an earlier one) after the first chunk — a batch not ahead of use. elem: element key → its index"
  [bs elem]
  {:batches (count bs)
   :late (filterv (fn [{:keys [keys reading]}]
                    (and reading (pos? (chunk-of reading))
                         (some (fn [k] (when-let [j (elem k)] (<= (chunk-of j) (chunk-of reading)))) keys)))
                  bs)})

(deftest u9-nth-across-a-vector-reads-ahead
  (let [reading (atom nil)
        [w s p] (setup reading)
        n 1000
        xs (vec (map (fn [i] (str "message " i)) (range n)))
        elem (into {} (map (fn [i] [(band-key (nth xs i)) i])) (range n))]
    (a/reset! w {:msgs xs})
    (let [r (a/remote-atom cfg p)
          v (a/deref r)
          msgs (:msgs v)]
      (reset! (:log s) [])
      (doseq [i (range n)]
        (reset! reading i)
        (is (= (nth xs i) (nth msgs i))))
      (let [bs (read-batches @(:log s))
            {:keys [batches late]} (ahead-report bs elem)
            elem-batches (filter (fn [bt] (some elem (:keys bt))) bs)]
        (println "U9 (nth msgs 0..999):" (count (gets @(:log s))) "GETs in" batches "batches;"
                 (count elem-batches) "fetched elements, at reads" (mapv :reading elem-batches))
        (is (<= (quot n 32) batches (+ 6 (quot (+ n 31) 32))) "about n/32 batches")
        (is (= [] late) "every element batch after the first chunk is issued a chunk ahead of its use")
        (is (every? (fn [bt] (zero? (mod (:reading bt) 32))) elem-batches) "issued at a chunk's first element")))))

(deftest u9-rings-fetch-each-element-tree-ahead
  (let [reading (atom nil)
        [w s p] (setup reading)
        n 200
        xs (vec (map (fn [i] {:ts i :author (str "a" (mod i 7)) :text (str "text " i)}) (range n)))]
    (a/reset! w {:msgs xs})
    (let [store @(:store s)
          ;; every block of message i's own tree: its root and what it names, down
          tree-of (fn [x] (loop [front [(band-key x)] out #{}]
                            (if (empty? front) out
                                (recur (vec (mapcat (fn [k] (codec/child-keys (vec (get store k)))) front)) (into out front)))))
          elem (reduce (fn [m i] (reduce (fn [m k] (if (contains? m k) m (assoc m k i))) m (tree-of (nth xs i)))) {} (range n))
          r (a/remote-atom cfg p)
          msgs (:msgs (a/deref r))]
      (reset! (:log s) [])
      (doseq [i (range n)]
        (reset! reading i)
        (is (= (str "text " i) (get (nth msgs i) :text))))
      (let [bs (read-batches @(:log s))
            {:keys [late]} (ahead-report bs elem)]
        (println "U9 (get (nth msgs i) :text), 200 maps:" (count (gets @(:log s))) "GETs in" (count bs) "batches of"
                 (mapv (comp count :keys) bs))
        (is (= [] late) "each message's tree is fetched a chunk ahead of its read")))))

(deftest writing-a-lazy-value
  (let [reading (atom nil)
        [w s p] (setup reading)]
    (a/reset! w value)
    (let [r (a/remote-atom cfg p)
          v (a/deref r)
          uk (lazy/root-key (:users v))]
      (testing "a swap leaving a lazy entry unchanged keeps its root key: none of its blocks fetched or written"
        (reset! (:log s) [])
        (a/swap! r assoc :flag true)
        (is (= [] (gets @(:log s))))
        (is (not-any? (fn [[m k]] (and (= "PUT" m) (= uk k))) @(:log s))))
      (testing "a swap changing a lazy entry realizes it and writes its new tree; a fresh reader reads it"
        (a/swap! r update :users assoc "u-new" "x")
        (let [v2 (a/deref (a/remote-atom cfg p))]
          (is (= "x" (get (:users v2) "u-new")))
          (is (= "name-3" (get (:users v2) "u3")))
          (is (true? (:flag v2)))
          (is (= (assoc value :flag true :users (assoc users "u-new" "x")) (lazy/realize v2))))))))

(deftest trunk-and-tree-entries-read-together
  (let [reading (atom nil)
        [w s p] (setup reading)
        trunk (a/remote-atom (dissoc cfg :layout) p)]
    (a/reset! trunk {:old {:a [1 2 3]}})
    (a/swap! w assoc :new {:b #{"x" "y"} :c '(1 2)})
    (let [v (a/deref (a/remote-atom cfg p))]
      (is (not (lazy/lazy? (:old v))) "a trunk image is decoded at deref, as before")
      (is (lazy/lazy? (:new v)))
      (is (= #{"x" "y"} (get-in v [:new :b])))
      (is (contains? (get-in v [:new :b]) "x"))
      (is (= '(1 2) (get-in v [:new :c])))
      (testing "the shells reduce as their collections do (a map's entries, a set's elements; the JVM reduces through
                the iterator)"
        (is (= #{"x" "y"} (into #{} (get-in v [:new :b]))))
        (is (= #{[:b #{"x" "y"}] [:c '(1 2)]} (into #{} (map (fn [e] [(key e) (lazy/realize (val e))])) (:new v)))))
      (is (= {:old {:a [1 2 3]} :new {:b #{"x" "y"} :c '(1 2)}} (lazy/realize v))))))
