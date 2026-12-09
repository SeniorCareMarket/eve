(ns eve.net.fold-pricing-test
  "A swap's price on the per-block layout (VSv1's per-node layout restored: every block of a collection its own blob under
   its key, eve.net.codec): a one-entry change uploads the blocks of the changed path — when the store lacks them —
   beside the swap's constants (the new root blob and the swap's graft); a scalar entry rides inline in the root blob, so
   only the constants move; the graft's branch and retired lists are the blocks a walk enters down the changed path
   (FORMAT.md §2.9); the retired keys are the old root blob, its graft and the blocks the handle's tally lets go — never a block the
   new value still reaches; a fetched tree in a form the codec does not write is refused (:non-canonical); the handle is
   the NetAtom type above the trunk atom contract."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.net.atom :as a]
            [eve.net.blobs :as blobs]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.net.graft :as graft]
            [eve.net.route :as route]
            [eve.net.run :as r]
            [eve.crypto-io :as io]
            [eve.net.sha256 :as sha]
            [eve.net.snapshot :as snap]
            [eve.net.stand-in :refer [stand-in]]))

(defn- sha-hex
  "the independent model's SHA-256 hex of binary x (eve.net.sha256 computes over a vector of 0..255)"
  [x]
  (sha/sha256-hex (io/ints x "sha-hex")))

(def ^:private cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "a1" :api-key "k"})

(defn- setup []
  (let [s (stand-in {})
        p {:request (:request s) :sleep (fn [_] nil) :now-ms (fn [] 1700000000000) :seed 42}
        ra (a/remote-atom cfg p)]
    ((:request s) {:method "POST" :url (str (:endpoint cfg) "/v1/domains/d1/atoms/a1/create")
                   :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"a1\"}"})
    [ra s p]))

(defn- puts [s] (map second (filter (fn [e] (= "PUT" (first e))) @(:log s))))
;; THE V2 WIRE (WIRE.md §7, 2026-12-07): the store keeps a blob under its ADDRESS (XXH3-128 of the whole blob); a
;; block is named by its SEAL (SHA-256 of its body), a root or graft by its REFERENCE (address ‖ seal). Uploads and
;; retired keys are addresses; a graft's lists are seals.
(defn- block-keys "the seals of the blocks a collection is cut into" [v] (set (keys (:blocks (codec/encode v)))))
(defn- addresses "the store addresses the handle's route index holds for seals" [ra seals]
  (set (map (fn [sl] (or (blobs/address-of (.-cfg ra) sl) (str "no-route:" sl))) seals)))
(defn- root-key "the current root's reference" [ra] (:root-key @(.-state ra)))
(defn- graft-key
  "the reference of the graft the atom's current root was written with: a swap supersedes it with its root, so it
   retires beside the old root blob (JOURNAL-AND-NTM.md §5 D3: before, every graft leaked)"
  [s] (get-in @(:state s) [:atoms "a1" :graft_sha]))

(defn- swap-graft
  "the uploaded address whose blob is this swap's graft — the GRFT V3 record naming old-root → new-root (their seals)
   — or nil when no uploaded blob's body decodes as that graft"
  [s uploaded old-root new-root]
  (first (filter (fn [k] (try (let [g (graft/decode (route/body-of (get @(:store s) k)))]
                                (and (= (route/ref-seal old-root) (:old-root g)) (= (route/ref-seal new-root) (:new-root g))))
                              (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) _ false)))
                 uploaded)))

(deftest a-one-entry-change-is-priced-per-changed-path
  (testing "a collection entry: its changed path's blocks upload beside the new root and the graft; the old root and
            the replaced blocks retire"
    (let [[ra s _] (setup)]
      (a/reset! ra {:a [1] :b [2] :c [3]})
      (let [before (set (keys @(:store s)))
            old-root (root-key ra)
            old-graft (graft-key s)]
        (a/swap! ra assoc :b [20])
        (let [uploaded (set (remove before (keys @(:store s))))
              retired (set (get-in @(:state s) [:atoms "a1" :retired]))
              new-root (root-key ra)
              gk (swap-graft s uploaded old-root new-root)
              g (graft/decode (route/body-of (get @(:store s) gk)))]
          (is (some? gk) "one of the uploads is this swap's graft, naming old-root → new-root")
          (is (= (block-keys [20]) (set (:blobs g))) "the graft names the changed path's blocks as this swap's upload")
          (is (= (block-keys [20]) (set (:branch g))) "its branch: the new side's blocks entered down the changed path")
          (is (= (block-keys [2]) (set (:retired g))) "its retired: the old side's")
          (is (= (into #{(route/ref-address new-root) gk} (addresses ra (block-keys [20]))) uploaded)
              "the changed path's blocks, the new root blob and the graft — nothing else is PUT")
          (is (= (into #{(route/ref-address old-root) (route/ref-address old-graft)} (addresses ra (block-keys [2]))) retired)
              "exactly the old root, its graft and the replaced blocks retire; unchanged entries' blocks stay")
          (is (= {:a [1] :b [20] :c [3]} (a/deref (a/remote-atom cfg (.-platform ra))))
              "and the value reads back whole, from a fresh handle")))))
  (testing "a deep change: only the path to it is imaged"
    (let [[ra s _] (setup)
          big (into {} (map (fn [i] [(str "k" i) {:n i}]) (range 300)))]
      (a/reset! ra {:m big})
      (let [before (set (keys @(:store s)))]
        (a/swap! ra assoc-in [:m "k7" :n] -7)
        (let [uploaded (set (remove before (keys @(:store s))))
              g (a/last-swap ra)]
          (is (<= (count uploaded) 8) "the path (root, a node or two, the changed map's two blocks) + root blob + graft")
          (is (= (count (:branch g)) (count (:retired g))) "a path in, a path out")
          (is (= (get-in (a/deref (a/remote-atom cfg (.-platform ra))) [:m "k7" :n]) -7))))))
  (testing "a scalar entry has no block: its bytes ride in the root blob, so only the root and the graft move"
    (let [[ra s _] (setup)]
      (a/reset! ra {:a 1 :b 2 :c 3})
      (let [before (set (keys @(:store s)))
            old-root (root-key ra)
            old-graft (graft-key s)]
        (a/swap! ra assoc :b 20)
        (let [uploaded (set (remove before (keys @(:store s))))
              retired (set (get-in @(:state s) [:atoms "a1" :retired]))
              new-root (root-key ra)
              gk (swap-graft s uploaded old-root new-root)]
          (is (some? gk) "one of the uploads is this swap's graft")
          (is (= #{(route/ref-address new-root) gk} uploaded)
              "no block exists to PUT — the new root blob and the graft are the whole upload")
          (is (= #{(route/ref-address old-root) (route/ref-address old-graft)} retired) "only the old root (and its graft) retires")
          (is (= {:a 1 :b 20 :c 3} (a/deref (a/remote-atom cfg (.-platform ra))))
              "and the value reads back whole, from a fresh handle")))))
  (testing "a block another entry still holds is neither uploaded again nor retired: the tally counts holders"
    (let [[ra s _] (setup)]
      (a/reset! ra {:a [9] :b [2]})
      (let [before (set (keys @(:store s)))
            old-root (root-key ra)
            old-graft (graft-key s)]
        (a/swap! ra assoc :b [9])
        (let [uploaded (set (remove before (keys @(:store s))))
              retired (set (get-in @(:state s) [:atoms "a1" :retired]))
              new-root (root-key ra)
              gk (swap-graft s uploaded old-root new-root)]
          (is (some? gk) "one of the uploads is this swap's graft")
          (is (= #{(route/ref-address new-root) gk} uploaded)
              "[9]'s blocks are in the store already (the HEAD dedup) — the root and the graft only")
          (is (= (into #{(route/ref-address old-root) (route/ref-address old-graft)} (addresses ra (block-keys [2]))) retired)
              "the old root and the blocks whose holders fell to zero retire"))
        (let [old-root (root-key ra)
              old-graft (graft-key s)]
          (a/swap! ra dissoc :a)
          (is (= #{(route/ref-address old-root) (route/ref-address old-graft)} (set (get-in @(:state s) [:atoms "a1" :retired])))
              ":b still holds [9]: dropping :a retires no block"))))))

(deftest a-non-canonical-tree-is-refused
  (let [[_ s p] (setup)
        kb (snap/trunk-bytes :x)
        ;; a v2 root blob: the VSNP body and its route trailer (one route, the entry's tree: its blocks are all in the
        ;; cache handed in, so the address is never fetched)
        blob-of (fn [k] (route/blob (snap/frame [[kb (snap/slot k)]]) [(apply str (repeat 32 "0"))]))
        {:keys [root blocks]} (codec/encode [1 2])
        img (get blocks root)
        ;; the vector root with its count off by one: decodes as blocks, is not the image the codec writes for it
        bad (b/join [(b/slice img 0 1) (b/of-ints [3]) (b/slice img 2 (b/bcount img))])
        bk (sha-hex bad)]
    (testing "the canonical tree decodes"
      (is (= {:x [1 2]} (:value (r/run p (a/value-step cfg (blob-of root) blocks))))))
    (testing "a tree in another form is refused :non-canonical"
      (is (= :non-canonical
             (try (r/run p (a/value-step cfg (blob-of bk) (assoc blocks bk bad)))
                  :no-throw
                  (catch #?(:cljs :default :lpy python/Exception :jank jank.runtime.object_ref :default Exception) e
                    (:type (ex-data e)))))))))

(deftest the-handle-answers-the-atom-contract
  (let [[ra _ p] (setup)]
    (is (= p (.-platform ra)) "the handle's fields answer as before the re-expression")
    (a/reset! ra {:a 1})
    (is (= {:a 1} (a/deref ra)))
    (is (true? (a/compare-and-set! ra {:a 1} {:a 2})) "CAS from the held value commits")
    (is (= {:a 2} (a/deref ra)))
    (is (false? (a/compare-and-set! ra {:a 1} {:a 3})) "CAS from a stale value refuses, one attempt")
    (is (= {:a 2} (a/deref ra)) "the refused CAS changed nothing")
    (is (= {:a 2 :b 1} (a/swap! ra assoc :b 1)) "swap! answers the committed value")))
