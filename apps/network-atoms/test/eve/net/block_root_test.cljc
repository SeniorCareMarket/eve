(ns eve.net.block-root-test
  "eve.net.atom's BLOCK ROOT (cfg :root :block; aegis/docs/chat-peer IMPL-PLAN U6, U2-REGION-OPENING.md §2a) against the
   in-process broker and store (eve.net.stand-in): the value is one tree and the root its root block — the root blob that
   block's stored blob, the root key its reference (the blob's XXH3-128 ‖ the image's SHA-256); a fresh handle reads it
   back; a swap's graft lists are the blocks a walk enters down the changed path; and the claim fn sees the region
   opening — exactly the graft's keys with their images, each answering to its seal — and its bytes ride the CAS as
   the aegis field."
  (:require [clojure.test :refer [deftest is testing]]
            [eve.net.atom :as a]
            [eve.net.bytes :as b]
            [eve.net.codec :as codec]
            [eve.net.route :as route]
            [eve.net.stand-in :refer [stand-in]]))

(def ^:private cfg {:endpoint "https://broker.example" :domain-id "d1" :atom-id "chat" :api-key "k" :root :block})

(defn- setup
  ([] (setup {}))
  ([opts]
   (let [s (stand-in {})
         p {:request (:request s) :sleep (fn [_]) :now-ms (fn [] 1700000000000) :seed 7}
         ra (a/remote-atom (merge cfg opts) p)]
     ((:request s) {:method "POST" :url (str (:endpoint cfg) "/v1/domains/d1/atoms/chat/create")
                    :headers {"Authorization" "Bearer k"} :body "{\"atom_id\":\"chat\"}"})
     [ra s p])))

(defn- row [s] (get-in @(:state s) [:atoms "chat"]))

(defn- cas-bodies "the JSON bodies of the cas-root requests the broker received" [s]
  (keep (fn [[m url bd]] (when (and (= "POST" m) (string? url) (re-find #"/cas-root$" url)) bd)) @(:log s)))

(defn- chat [n]
  {:rooms {:public {:messages (mapv (fn [i] {:id (str "m" i) :author "alice" :ts i :ciphertext (apply str (repeat 40 (str i)))}) (range n))}}
   :aegis {:spent {}}})

(deftest a-block-root-is-the-root-block
  (let [[ra s p] (setup)]
    (testing "an empty block-root atom derefs to nil (no root yet)"
      (is (nil? (a/deref ra))))
    (testing "swap! commits one tree: the root blob is its root block's stored blob, the root key that blob's reference"
      (let [v (chat 3)]
        (is (= v (a/swap! ra (fn [_] v))))
        (let [r (row s)
              blob (b/from-b64 (:root_blob r))
              body (route/body-of blob)
              {:keys [root blocks]} (codec/encode v)]
          (is (route/ref-ok? (:root_key r) blob) "the blob answers to the key: XXH3-128 address and SHA-256 seal")
          (is (= root (route/ref-seal (:root_key r))) "the seal is the tree's root key (the codec's, the claim's)")
          (is (= (get blocks root) body) "the body is the root block's image, not a VSNP snapshot")
          (is (= :map-root (codec/block-kind body)))
          (is (= blob (get @(:store s) (route/ref-address (:root_key r)))) "the root block is in the store under its address"))))
    (testing "a fresh handle reads the tree back from the root"
      (is (= (chat 3) (a/deref (a/remote-atom cfg p)))))))

(deftest the-claim-sees-the-graft-as-the-region-opening
  (let [seen (atom [])
        [ra s] (setup {:claim (fn [ctx] (swap! seen conj ctx) (b/utf8 (str "claim over " (:new-seal ctx))))})]
    (a/swap! ra (fn [_] (chat 200)))
    (testing "genesis: the opening is the whole new tree (branch = every block, nothing retired)"
      (let [ctx (first @seen) {:keys [blocks]} (codec/encode (chat 200))]
        (is (nil? (:old-seal ctx)))
        (is (= [] (:retired ctx)))
        (is (= (set (keys blocks)) (set (:branch ctx))))
        (is (= (set (:branch ctx)) (set (keys (:opening ctx)))))))
    (testing "the claim's bytes ride the CAS as the aegis field"
      (let [bd (last (cas-bodies s))]
        (is (= (str "claim over " (:new-seal (first @seen))) (b/utf8->str (b/from-b64 (get bd "aegis")))))))
    (let [r0 (row s)]
      (a/swap! ra update-in [:rooms :public :messages] conj {:id "m200" :author "bob" :ts 200 :ciphertext "new"})
      (let [ctx (second @seen) r1 (row s)
            op (:opening ctx)]
        (testing "an append: the opening is the graft's keys with their images — the old root retired, the new in branch"
          (is (= (route/ref-seal (:root_key r0)) (:old-seal ctx)))
          (is (= (route/ref-seal (:root_key r1)) (:new-seal ctx)))
          (is (some #{(:new-seal ctx)} (:branch ctx)))
          (is (some #{(:old-seal ctx)} (:retired ctx)))
          (is (= (set (concat (:branch ctx) (:retired ctx))) (set (keys op))))
          (is (empty? (filter (set (:branch ctx)) (:retired ctx))) "no block on both sides"))
        (testing "every image answers to its seal: the broker can verify the opening from the opening alone"
          (is (every? (fn [[k img]] (route/seal-ok? k img)) op)))
        (testing "the CAS retires the old root's blob and carries the new claim"
          (is (contains? (set (:retired r1)) (route/ref-address (:root_key r0))))
          (is (= (str "claim over " (:new-seal ctx)) (b/utf8->str (b/from-b64 (get (last (cas-bodies s)) "aegis"))))))))))

(defn- append-opening
  "the region opening of one append to a chat atom of n messages: {:opening :tree} (the block counts)"
  [n]
  (let [seen (atom nil)
        [ra _] (setup {:claim (fn [ctx] (reset! seen ctx) nil)})]
    (a/swap! ra (fn [_] (chat n)))
    (a/swap! ra update-in [:rooms :public :messages] conj {:id "mX" :author "bob" :ts n :ciphertext "new"})
    {:opening (count (:opening @seen)) :tree (count (:blocks (codec/encode (:new-value @seen))))}))

(deftest the-opening-does-not-grow-with-the-atom
  ;; MEASURED (bb, eve ceaacdd7 + this change): 21 blocks at 200 messages (an 824-block tree) and at 2,000 (8,082): the
  ;; new side's root, :rooms and :public map roots and HAMT nodes, the vector's root and tail node, the new message; the
  ;; old side's same path
  (let [small (append-opening 200) large (append-opening 2000)]
    (is (< (* 9 (:tree small)) (:tree large)) "the tree grew ten-fold")
    (is (= (:opening small) (:opening large)) (str "the opening stayed the path: " small " → " large))
    (is (< (* 30 (:opening large)) (:tree large)))))

(defn- header-for
  "a 256-byte header standing for the root's own (its bytes name the new seal and the epoch, so each write's differs)"
  [ctx]
  (let [seed (b/unhex (:new-seal ctx))]
    (b/of-ints (map (fn [i] (mod (+ (b/ubyte seed (mod i 32)) i (:epoch ctx)) 256)) (range route/HEADER)))))

(deftest a-stamped-root-carries-its-header-in-the-root-block
  (let [stamps (atom [])
        [ra s p] (setup {:stamp (fn [ctx] (let [h (header-for ctx)] (swap! stamps conj [ctx h]) h))})]
    (a/swap! ra (fn [_] (chat 20)))
    (let [[ctx0 h0] (first @stamps) r0 (row s) blob0 (b/from-b64 (:root_blob r0))]
      (testing "the root blob is a stamped root: its own header a region of it, the seal the image's"
        (is (= h0 (route/header-of blob0)))
        (is (= (:new-seal ctx0) (route/ref-seal (:root_key r0))))
        (is (route/ref-ok? (:root_key r0) blob0) "the address covers the header, the seal the body")
        (is (= (get (:blocks (codec/encode (chat 20))) (:new-seal ctx0)) (route/body-of blob0))
            "the body is the root block's image, unchanged by the stamp"))
      (testing "the store holds the stamped root under the key's address, and no plain copy of it"
        (is (= blob0 (get @(:store s) (route/ref-address (:root_key r0)))))
        (is (not (contains? @(:store s) (route/address-hex (route/blob (route/body-of blob0) (second (route/split blob0))))))))
      (testing "the writer and a fresh reader both answer the header"
        (is (= h0 (a/root-header ra)))
        (let [rd (a/remote-atom cfg p)]
          (is (= (chat 20) (a/deref rd)))
          (is (= h0 (a/root-header rd)))))
      (a/swap! ra update-in [:rooms :public :messages] conj {:id "m20" :author "bob" :ts 20 :ciphertext "new"})
      (let [[ctx1 h1] (second @stamps) r1 (row s)]
        (testing "the next write stamps its own root, handed the old root's key and seal"
          (is (= (:root_key r0) (:old-key ctx1)))
          (is (= (:new-seal ctx0) (:old-seal ctx1)))
          (is (= h1 (route/header-of (b/from-b64 (:root_blob r1)))))
          (is (contains? (set (:retired r1)) (route/ref-address (:root_key r0))) "the old stamped root is retired"))
        (testing "a reader whose deref carries no root blob fetches the stamped root from the store, header and all"
          (swap! (:state s) update-in [:atoms "chat"] dissoc :root_blob)
          (let [rd (a/remote-atom cfg p)]
            (is (= 21 (count (get-in (a/deref rd) [:rooms :public :messages]))))
            (is (= h1 (a/root-header rd)))))))))

(deftest an-unstamped-root-has-no-header
  (let [[ra s p] (setup)]
    (a/swap! ra (fn [_] {:a 1}))
    (is (nil? (route/header-of (b/from-b64 (:root_blob (row s))))))
    (is (nil? (a/root-header ra)))
    (is (nil? (a/root-header (doto (a/remote-atom cfg p) a/deref))))))

(deftest an-atom-with-no-claim-fn-sends-no-aegis-field
  (let [[ra s] (setup)]
    (a/swap! ra (fn [_] {:a 1}))
    (is (not (contains? (last (cas-bodies s)) "aegis")))))

(defn- record [who n]
  (codec/attest {:id (str "m" n) :author who :ts n :ciphertext (str "c" n)}
                {:epoch n :spec-id (b/of-ints (repeat 32 3)) :evaluator (b/of-ints (repeat 16 4)) :group-root (b/of-ints (repeat 32 n))
                 :principal-commit nil}))

(deftest an-attested-record-is-stored-as-a-record-blob
  ;; aegis FORMAT.md §2.6: a record's digest is SHA-256(image ‖ band) — before eve.net.route kind 4 the record went out as
  ;; a kind-2 blob of its image alone, whose SHA-256 is not its key, so no reader could believe it
  (let [seen (atom [])
        [ra s p] (setup {:claim (fn [ctx] (swap! seen conj ctx) nil)})
        v {:rooms {:public {:messages [(record "alice" 1) (record "bob" 2)]}}}
        {:keys [blocks]} (codec/encode v)
        recs (into {} (filter (fn [[_ img]] (codec/attestation img))) blocks)]
    (is (= 2 (count recs)))
    (a/swap! ra (fn [_] v))
    (testing "each record's blob is kind 4, its band beside its image, answering to the record's digest"
      (let [stored (vals @(:store s))]
        (doseq [[k img] recs]
          (let [bl (some (fn [bl] (when (= 4 (b/ubyte bl (dec (b/bcount bl)))) (when (= img (route/body-of bl)) bl))) stored)]
            (is (some? bl) (str "a kind-4 blob for " k))
            (is (= (codec/attest-band (codec/attestation img)) (route/band-of bl)))
            (is (= k (route/seal-hex (route/sealed (route/parts bl)))))))))
    (testing "the claim's opening gives a record the bytes its seal covers: image ‖ band"
      (let [op (:opening (first @seen))]
        (doseq [[k img] recs]
          (is (= (b/join [img (codec/attest-band (codec/attestation img))]) (get op k)))
          (is (route/seal-ok? k (get op k))))))
    (testing "a fresh reader believes each record and gives it its attestation back"
      (let [got (a/deref (a/remote-atom cfg p))
            ms (get-in got [:rooms :public :messages])]
        (is (= v got))
        (is (= (map codec/attestation (get-in v [:rooms :public :messages])) (map codec/attestation ms)))))
    (testing "and writes over it: the records it read keep their keys (no re-encode under another digest)"
      (let [rd (a/remote-atom cfg p)]
        (a/swap! rd update-in [:rooms :public :messages] conj (record "carol" 3))
        (is (= 3 (count (get-in (a/deref (a/remote-atom cfg p)) [:rooms :public :messages]))))))))
