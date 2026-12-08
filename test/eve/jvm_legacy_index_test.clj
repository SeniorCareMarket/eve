(ns eve.jvm-legacy-index-test
  "Maps and sets a JVM or bb build wrote before FORMAT-DECISIONS §6 stay
   readable and writable. That build indexed a node at shift 30 by bits 30-34
   of the hash's sign-extended long, so a negative-hash key sits 28 slots
   above the 32-bit pattern's slot (30/31 for 2/3). The int keys 3643569 and
   4981328 (trie hashes 138659 and -2147344989, equal in their low 30 bits) meet
   in such a node; each value below is written with the old :clj arm in force and
   read, updated and removed with today's. (The keys were 371 and 53312 while the
   trie hash was Murmur3; since 2026-12-08 it is eve.hamt-util/key-hash, XXH3-128
   folded. A domain such a build wrote is V2 and refused at open, so this pins
   node-bit's arithmetic, not a readable file.)"
  (:require [clojure.test :refer [deftest is testing]]
            [eve.deftype-proto.alloc :as alloc]
            [eve.hamt-util :as hu]
            [eve.map :as eve-map]
            [eve.codec :as codec]
            [eve.set :as eve-set]))

(defn- pre-fix-mask-hash
  "eve.hamt-util/mask-hash's :clj arm before §6. Primitive-hinted like mask-hash (step 3), so a with-redefs of it
   satisfies the IFn$LLL interface its callers were compiled against."
  ^long [^long kh ^long shift]
  (bit-and (unsigned-bit-shift-right kh shift) 0x1f))

(defn- legacy-map [sio m]
  (eve-map/jvm-eve-hash-map-from-offset
   sio (with-redefs [hu/mask-hash pre-fix-mask-hash] (eve-map/jvm-write-map! sio m))))

(defn- legacy-set [sio s]
  (eve-set/jvm-eve-hash-set-from-offset
   sio (with-redefs [hu/mask-hash pre-fix-mask-hash]
         (eve-set/jvm-write-set! sio (partial codec/value+sio->eve-bytes sio) s))))

(deftest the-keys-meet-at-shift-30
  (is (= [138659 -2147344989]
         (mapv #(hu/key-hash (codec/value->eve-bytes %)) [3643569 4981328])))
  (is (= [2 30] [(hu/mask-hash -2147344989 30) (pre-fix-mask-hash -2147344989 30)])))

(deftest legacy-map-reads
  (let [m (legacy-map (alloc/make-jvm-heap-slab-ctx {}) {3643569 :a 4981328 :b})]
    (is (= :b (get m 4981328)))
    (is (= :a (get m 3643569)))
    (is (contains? m 4981328))
    (is (= [4981328 :b] (vec (find m 4981328))))
    (is (= 2 (count m)))
    (is (= {3643569 :a 4981328 :b} (into {} m)))
    (is (= m {3643569 :a 4981328 :b}))))

(deftest legacy-map-writes
  (let [m (legacy-map (alloc/make-jvm-heap-slab-ctx {}) {3643569 :a 4981328 :b})]
    (testing "assoc replaces the key where it was written, never adds it twice"
      (let [m2 (assoc m 4981328 :c)]
        (is (= 2 (count m2)))
        (is (= :c (get m2 4981328)))
        (is (= {3643569 :a 4981328 :c} (into {} m2)))))
    (testing "dissoc removes it"
      (let [m3 (dissoc m 4981328)]
        (is (= 1 (count m3)))
        (is (nil? (get m3 4981328)))
        (is (= {3643569 :a} (into {} m3)))))))

(deftest legacy-set-reads-and-writes
  (let [s (legacy-set (alloc/make-jvm-heap-slab-ctx {}) #{3643569 4981328})]
    (is (contains? s 4981328))
    (is (= 4981328 (get s 4981328)))
    (is (= 2 (count s)))
    (is (= 2 (count (conj s 4981328))) "conj of a present member adds nothing")
    (let [s2 (disj s 4981328)]
      (is (= 1 (count s2)))
      (is (not (contains? s2 4981328)))
      (is (= #{3643569} (into #{} s2))))))
