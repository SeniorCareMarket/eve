(ns eve.net.tree-test
  "The per-block layout end to end (VSv1's per-node layout restored, 0621c9989: \"the tree structure IS the chunking\"):
   a collection entry is the kernel's 64-byte slot naming its root block by content, and every block is its own blob
   whose key is its ExtCID v3 digest (FORMAT.md §2.6 — the SHA-256 of its seal image, a set root's XOR 0xEE…; the codec's
   images are pinned to the kernel's by codec-fixture-test); the slot, the graft's lists and the CAS's retired keys name
   the same keys the store holds. The writer names a skeleton (WIRE.md §4) — the branch blocks — on every CAS; the broker
   answers it on deref and pushes it; a reader takes it in ahead of use (deref, on-push!). A 256-byte reference (an
   atom written before this layout) is refused. GETs are counted at the store: eve's own read fetches the whole tree,
   each block once, level by level."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.net.atom :as a]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.net.graft :as graft]
            [eve.net.run :as r]
            [eve.net.wire :as wire]
            [eve.net.sha256 :as sha]
            [eve.net.snapshot :as snap]
            [eve.net.stand-in :refer [stand-in]]))

(def ^:private cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k"})

(defn- setup []
  (let [s (stand-in {})
        p {:request (:request s) :sleep (fn [_] nil) :now-ms (fn [] 1700000000000) :seed 42}
        ra (a/remote-atom cfg p)]
    ((:request s) {:method "POST" :url (str (:endpoint cfg) "/v1/domains/d1/atoms/a1/create")
                   :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
    [ra s p]))

(defn- gets [s] (count (filter (fn [e] (= "GET" (first e))) @(:log s))))
(defn- reads [s] (count (filter (fn [e] (and (= "POST" (first e)) (re-find #"/presign$" (second e))
                                             (= "read" (get (nth e 2) "mode"))))
                                @(:log s))))
(defn- xor-ee [k] (b/hex (map (fn [x] (bit-xor x 0xEE)) (b/unhex k))))

(def ^:private users (into {} (map (fn [i] [(str "u" i) {:name (str "user " i) :age i}]) (range 1000))))
(def ^:private msgs (mapv (fn [i] {:ts i :author (str "a" (mod i 7)) :text (str "message " i)}) (range 1000)))

(deftest every-node-key-is-its-extcid-v3-digest
  (let [[ra s _] (setup)
        v {:users {"u1" {:tags #{"x" "y"}}} :msgs [1 2 3] :l '(1 2)}]
    (a/reset! ra v)
    (let [{:keys [blob]} (a/snapshot v)
          slots (into {} (map (fn [[kb vb]] [(snap/trunk-value kb) vb]) (snap/unframe blob)))
          stored @(:store s)]
      (testing "each entry's slot names the root block the codec cuts — the key the kernel seals it under"
        (doseq [[k x] v]
          (is (= (:root (codec/encode x)) (snap/slot-key (get slots k))) (str k))))
      (testing "every stored block's key is the SHA-256 of its image (a set root's XOR 0xEE…)"
        (doseq [[k bs] stored
                :when (#{:map-root :node :vec-root :vec-node :list-root :list-node :value} (codec/block-kind bs))]
          (is (or (= k (sha/sha256-hex bs)) (= k (xor-ee (sha/sha256-hex bs)))) k)))
      (testing "a set root is stored under its SHA XOR 0xEE…"
        (let [{:keys [root blocks set-root?]} (codec/encode #{"x" "y"})]
          (is set-root?)
          (is (= root (xor-ee (sha/sha256-hex (get blocks root)))))
          (is (contains? stored root))))
      (testing "the graft names the keys the store holds"
        (let [g (graft/decode (get stored (get-in @(:state s) [:atoms "a1" :graft_sha])))]
          (is (seq (:branch g)))
          (is (every? (fn [k] (contains? stored k)) (:branch g))))))))

(deftest the-skeleton-rides-the-cas-the-deref-and-the-push
  (let [[ra s p] (setup)]
    (a/reset! ra {:users users :msgs msgs :n 1})
    (let [row (get-in @(:state s) [:atoms "a1"])
          skel (snap/skeleton-keys (b/from-b64 (:skeleton_blob row)))]
      (testing "the CAS carried the skeleton: the maps' roots and HAMT nodes, the vector's root — no element, no value block"
        (is (< 30 (count skel) (inc a/SKEL-MAX)))
        (is (every? (fn [k] (#{:map-root :node :vec-root :list-root} (codec/block-kind (get @(:store s) k)))) skel))
        (is (= (:skeleton_sha row) (sha/sha256-hex (b/from-b64 (:skeleton_blob row))))))
      (testing "a watch push carries it, and a peer takes it in: the skeleton's blocks in one read batch per 100 keys"
        (let [peer (a/remote-atom cfg p)
              g0 (gets s) r0 (reads s)
              named (a/on-push! peer {"type" "root-changed" "atom_id" "a1" "root_key" (:root_key row)
                                      "epoch" (:epoch row) "skeleton_blob" (:skeleton_blob row)})]
          (is (= skel named))
          (is (= (count skel) (- (gets s) g0)) "one GET per skeleton block")
          (is (= 2 (- (reads s) r0)) "128 keys: two presign calls of at most 100")
          (testing "and its deref fetches only what the skeleton did not hold"
            (let [g1 (gets s)
                  v (a/deref peer)
                  total (count (set (mapcat (fn [x] (keys (:blocks (codec/encode x)))) [users msgs])))]
              (is (= (get users "u500") (get (:users v) "u500")))
              (is (= (- total (count skel)) (- (gets s) g1)) "every other block once")))))
      (testing "a fresh deref: the skeleton first, then the tree level by level, every block once"
        (let [g0 (gets s)
              v (a/deref (a/remote-atom cfg p))
              total (count (set (mapcat (fn [x] (keys (:blocks (codec/encode x)))) [users msgs])))]
          (is (= (nth msgs 500) (nth (:msgs v) 500)))
          (is (= total (- (gets s) g0)) "eve's own read: the whole tree, each block one GET"))))))

(deftest an-old-reference-restarts-at-genesis
  (let [[ra s p] (setup)
        old (b/join [(repeat 32 0) (b/u32le 3) (repeat 4 0) (b/u32le 1) (repeat 36 0) (repeat 32 7) (repeat 144 0)])
        blob (snap/frame [[(snap/trunk-bytes :x) old]])
        type-of (fn [thunk] (try (thunk) :no-throw
                                 (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e
                                   (:type (ex-data e)))))]
    (testing "a 256-byte reference is refused, never misread"
      (is (= :old-reference (type-of (fn [] (doall (snap/entries blob))))))
      (is (snap/old-references? blob)))
    (testing "an atom whose root holds one: deref refuses; reset! replaces it unread"
      (is (= "ok" (:status (r/run p (wire/cas-root cfg {:old-key nil :new-key (sha/sha256-hex blob) :root-blob blob :root-count 1})))))
      (is (= :old-reference (type-of (fn [] (a/deref ra)))))
      (is (= {:x [1]} (a/reset! ra {:x [1]})))
      (is (= {:x [1]} (a/deref (a/remote-atom cfg p))) "a fresh reader reads the restarted atom")
      (is (some #{(sha/sha256-hex blob)} (get-in @(:state s) [:atoms "a1" :retired])) "the old root blob retired"))))

(deftest a-scalar-is-never-read-as-a-slot
  (doseq [x [nil true false 0 -1 2147483647 4294967296 2.5 "" "s" (apply str (repeat 61 "a")) :k :ns/k 'sym \c]]
    (let [bs (snap/serialize-scalar x)]
      (is (not (snap/ref-slot? bs)) (pr-str x))
      (is (= x (snap/unserialize bs)) (pr-str x)))))
