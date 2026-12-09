(ns eve.net.remote-atom-test
  "Unit 4.4 (eve/doc/network-atoms/IMPL-PLAN.md §6.4): eve.net.atom against the in-process production broker and store
   (eve.net.stand-in) — T-4.4 every swap PUTs the changed blocks, each under the SHA of its bytes; T-4.5 a nested map's
   inner blocks are uploaded; T-4.6 a 409 reaches the conflict branch and the retry wins; T-4.7 a 403 throws once; the
   lease held, released and renewed, and held to the end of a read region (eve.alpha/$); the root blob a VSNP snapshot
   whose key is its reference (WIRE.md §5: its XXH3-128 address ‖ the SHA-256 of the snapshot); the retired keys."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [eve.read-region :as rr]
            [eve.net.atom :as a]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.crypto-io :as io]
            [eve.net.sha256 :as sha]
            [eve.net.snapshot :as snap]
            [eve.net.blobs :as blobs]
            [eve.net.route :as route]
            [eve.net.stand-in :refer [stand-in]]))

(defn- sha-hex
  "the independent model's SHA-256 hex of binary x (eve.net.sha256 computes over a vector of 0..255)"
  [x]
  (sha/sha256-hex (io/ints x "sha-hex")))

(defn- routed "{seal {:address :blob}} of a whole encode's blocks ({seal body}): the blobs the store holds for them, routed
   as the writer routes them (eve.net.blobs: a small value child carried inline by its packed parent, kind 5)" [blocks]
  (blobs/route-blocks! (blobs/with-routes {}) blocks))

(def ^:private cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k"})

(defn- setup
  ([] (setup {}))
  ([opts]
   (let [s (stand-in opts)
         slept (atom [])
         p {:request (:request s) :sleep (fn [ms] (swap! slept conj ms)) :now-ms (fn [] 1700000000000) :seed 42}
         ra (a/remote-atom cfg p)]
     ((:request s) {:method "POST" :url (str (:endpoint cfg) "/v1/domains/d1/atoms/a1/create")
                    :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
     [ra s slept])))

(defn- puts [s] (map second (filter (fn [e] (= "PUT" (first e))) @(:log s))))

(deftest deref-and-swap
  (let [[ra s slept] (setup)]
    (testing "an empty atom derefs to {}"
      (is (= {} (a/deref ra))))
    (testing "swap! commits f's value; the broker holds the root key = the root blob's reference (its XXH3-128 address ‖
              the SHA-256 of its body, the snapshot), epoch 1"
      (is (= {:n 1} (a/swap! ra assoc :n 1)))
      (let [row (get-in @(:state s) [:atoms "a1"])
            blob (b/from-b64 (:root_blob row))]
        (is (= 1 (:epoch row)))
        (is (= (str (route/address-hex blob) (sha-hex (route/body-of blob))) (:root_key row)))
        (is (route/ref-ok? (:root_key row) blob))
        (is (= snap/MAGIC (b/read-u32le (route/body-of blob) 0)) "a VSNP body")
        (is (= 1 (:root_count row)))))
    (testing "T-4.4: every PUT is keyed by the XXH3-128 of its bytes (its address), each once"
      (let [ps (puts s)]
        (is (seq ps))
        (is (= (count ps) (count (distinct ps))))
        (is (every? (fn [k] (and (= 32 (count k)) (= k (route/address-hex (get @(:store s) k))))) ps))))
    (testing "T-4.5: a nested map's inner blocks reach the store, and a fresh handle reads the value back"
      (a/swap! ra assoc :deep {:a {:b [1 2 3 {:c #{"x" "y"}}]} :s "str" :d 2.5})
      (let [want {:n 1 :deep {:a {:b [1 2 3 {:c #{"x" "y"}}]} :s "str" :d 2.5}}
            {:keys [root blocks]} (codec/encode (:deep want))
            rs (routed blocks)]
        (is (every? (fn [[_ {:keys [address blob]}]] (= blob (get @(:store s) address))) rs)
            "every block of the nested value is stored, its blob under its address")
        (is (contains? @(:store s) (:address (get rs root))) "its root block among them")
        (is (= want (a/deref (a/remote-atom cfg (.-platform ra)))) "a fresh handle (empty cache) fetches and decodes it")))
    (testing "a swap retires the old root and the old blocks the new value no longer reaches"
      (let [old (get-in @(:state s) [:atoms "a1" :root_key])]
        (a/swap! ra update :deep dissoc :s)
        (let [retired (set (get-in @(:state s) [:atoms "a1" :retired]))]
          (is (contains? retired (route/ref-address old)) "the old root blob, by its address")
          (is (< 1 (count retired))))))
    (testing "reset! sets the value; no conflict, no backoff"
      (is (= {:x "y"} (a/reset! ra {:x "y"})))
      (is (= {:x "y"} (a/deref ra)))
      (is (= [] @slept)))))

;; a racer's roots are real roots (a value's snapshot blob under its SHA-256): a reader refuses a root its key does not
;; name (WIRE.md §2, JOURNAL-AND-NTM.md J7), so a racer that wrote a bare string would be a hostile write, not a race
(defn- racer-roots
  "n roots {:root_key :root_blob} of the values {:racer i}: written by a second handle on atom r1 of stand-in s"
  [s p n]
  (let [r (a/remote-atom (assoc cfg :atom-id "r1") p)]
    ((:request s) {:method "POST" :url (str (:endpoint cfg) "/v1/domains/d1/atoms/r1/create")
                   :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"r1\"}"})
    (vec (for [i (range n)]
           (do (a/reset! r {:racer i}) (select-keys (get-in @(:state s) [:atoms "r1"]) [:root_key :root_blob]))))))

(defn- race! [st root] (swap! st update-in [:atoms "a1"] merge root))

(deftest conflict-retries-then-wins
  (let [bumps (atom 0) roots (atom nil)
        [ra s slept] (setup {:before-cas (fn [st] (when (and @roots (zero? @bumps))
                                                    (swap! bumps inc)
                                                    (race! st (first @roots))))})
        _ (reset! roots (racer-roots s (.-platform ra) 1))
        c0 (:conflicts @(:state s))]
    (is (= {:racer 0 :n 1} (a/swap! ra assoc :n 1)) "T-4.6: the first CAS conflicts (409), the retry wins on the racer's value")
    (is (= 1 (- (:conflicts @(:state s)) c0)))
    (is (= 1 (count @slept)) "one backoff")
    (is (<= 5 (first @slept) 15) "attempt 0: 10 ms × (0.5 + a draw)")))

(deftest denied-throws-once
  (let [[ra s slept] (setup {:deny (fn [req] (some (fn [[kb _]] (str/includes? (apply str (map (fn [i] (char (b/ubyte kb i))) (range (b/bcount kb)))) "secret"))
                                                      (snap/unframe (b/from-b64 (get req "root_blob")))))})
        e (try (a/swap! ra assoc :secret 1) nil (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e e))]
    (is (= :policy-denied (:type (ex-data e))) "T-4.7")
    (is (= "spec-write-denied" (:reason (ex-data e))))
    (is (= [] @slept))
    (is (nil? (get-in @(:state s) [:atoms "a1" :root_key])) "nothing written")
    (is (= {:ok 1} (a/swap! ra assoc :ok 1)) "the handle is usable after a deny")))

(deftest retries-are-bounded
  (let [roots (atom nil) i (atom 0)
        [ra s slept] (setup {:before-cas (fn [st] (when @roots (race! st (nth @roots (swap! i inc)))))})
        _ (reset! roots (racer-roots s (.-platform ra) 52))
        e (try (a/swap! ra assoc :n 1) nil (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e e))]
    (is (= :retries-exhausted (:type (ex-data e))))
    (is (= 50 (count @slept)))
    (is (every? (fn [ms] (<= ms 3000)) @slept) "capped at 2000 ms × 1.5")))

(deftest the-lease-is-held
  (let [[ra s _] (setup)]
    (a/deref ra)
    (let [l1 (:lease-id @(.-state ra))]
      (is (contains? (:leases @(:state s)) l1))
      (a/deref ra)
      (is (= [l1] (:released @(:state s))) "the next deref releases the first lease"))
    (is (= :fresh (a/renew! ra)))
    (is (= :lost (a/renew! ra true)) "production's Worker has no renew route: the lease is released")
    (a/swap! ra assoc :n 1)
    (is (empty? (:leases @(:state s))) "no lease left on the broker")))

(deftest leases-in-a-read-region-are-held-until-it-exits
  (let [[ra s _] (setup)]
    (a/swap! ra assoc :n 1)
    ;; eve.alpha/$'s region (eve.atom/$* runs rr/run), entered without eve.alpha: the network atom needs no eve.atom,
    ;; so this test runs where eve/deftype does not yet (ValueScript); its values are plain data, nothing to materialize
    (let [held (rr/run (fn [] (a/deref ra) (a/deref ra) (:leases @(:state s))) identity)]
      (is (= 2 (count held)) "inside a read region ($) each deref's lease is held, the one the second replaced too")
      (is (empty? (:leases @(:state s))) "every one released as the region exits")
      (is (nil? (:lease-id @(.-state ra)))))))

(deftest an-encoded-value-is-the-vs-clients
  (testing "a snapshot entry for a collection is the kernel's 64-byte slot naming its root block by content"
    (let [{:keys [blob]} (a/snapshot {:v [1 2]})
          [[_ vb]] (snap/unframe blob)
          root (:root (codec/encode [1 2]))]
      (is (= 64 (count vb)))
      (is (= (concat (repeat 22 0) [3 0 1 0 0 0 0 0 0 0]) (take 32 vb)) "CID 0, inner 0, VERSION 3, FLAGS ACTIVE")
      (is (= root (snap/slot-key vb)) "the root block's key @32"))))

(deftest encrypted-blocks
  (testing "T-4.8: with the domain's gak every stored block is ciphertext (not its blob), keyed by its plaintext's
            address, and a reader holding the gak derefs the value equal"
    (let [gak (b/of-ints (range 200 232))
          s (stand-in {})
          p {:request (:request s) :sleep (fn [_] nil) :now-ms (fn [] 0) :seed 1}
          ecfg (assoc cfg :gak gak)
          ra (a/remote-atom ecfg p)
          v {:secret {:pin [1 2 3 4] :name "ada"}}]
      ((:request s) {:method "POST" :url (str (:endpoint cfg) "/v1/domains/d1/atoms/a1/create")
                     :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
      (a/reset! ra v)
      (let [rs (routed (:blocks (codec/encode (:secret v))))]
        (is (seq rs))
        (is (every? (fn [[_ {:keys [address blob]}]] (let [stored (get @(:store s) address)] (and stored (not= blob stored)))) rs)
            "the store holds ciphertext under each block's plaintext address")
        (is (= v (a/deref (a/remote-atom ecfg p))) "a fresh reader with the gak reads it")
        (is (thrown? #?(:cljs :default :lpy python/Exception :jank nil :default Exception) (a/deref (a/remote-atom cfg p)))
            "a reader without the gak fails the address check")))))

(deftest a-long-past-int32-round-trips
         ;; a top-level long is a snapshot entry's serial form, tag 7 (eve.net.snapshot); its reader in eve.net.atom once
         ;; lacked the tag, so every network write of a timestamp failed where the value was read back (the 0.9 capstone)
         (let [[ra _ _] (setup)
               want {:t 1792528000000
                     :neg -3000000000
                     :edge 2147483648
                     :int 2147483647
                     :nested {:t 1792528000000}}]
           (is (= want (a/reset! ra want)))
           (is (= want (a/deref (a/remote-atom cfg (.-platform ra))))
               "a fresh handle reads every long back")
           (is (= (assoc want :t 1792528000001) (a/swap! ra update :t inc))
               "a swap from the read value")))

(deftest a-swap-answering-its-value-commits-nothing
         ;; eve.thread's starved writer answers the value it was given (then takes a turn): over the network that attempt is a
         ;; read — a CAS of the same value would have to win the race the writer keeps losing
         (let [[ra s _] (setup)
               _ (a/reset! ra {:n 1})
               cas (fn []
                     (count (filter (fn [e]
                                      (str/includes? (str (second e))
                                                     "/cas-root")) @(:log s))))
               before (cas)]
           (is (= {:n 1} (a/swap! ra (fn [v] v))))
           (is (= before (cas)) "no CAS sent")
           (is (= {:n 2} (a/swap! ra update :n inc)))
           (is (= (inc before) (cas)) "a real change is CASed")))
