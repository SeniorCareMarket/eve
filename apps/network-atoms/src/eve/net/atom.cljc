(ns eve.net.atom
  "Unit 4.4 (eve/doc/network-atoms/IMPL-PLAN.md §6.4, §6.0): the network atom in portable cljc — the protocol of
   VS's src/vs/net/remote_atom.vs, so a VS client and an EVE client share one atom (WIRE.md §2, §7):

   - the value is a map; its ROOT BLOB is a VSNP snapshot of the top-level entries (eve.net.snapshot): a scalar
     entry inline as its canonical trunk bytes, a collection entry as the kernel's 64-byte slot naming its root block
     by content — every block of the collection its own blob (eve.net.codec, WIRE.md §7: VSv1's per-node layout, the
     tree structure the chunking) — and the ROOT KEY is the root blob's REFERENCE: its XXH3-128 address ‖ the SHA-256
     of the snapshot (WIRE.md §5, the v2 wire); the entries are ordered by their key's XXH3-128, so every host writes
     the same blob for a value. Inside the handle every block is named by its SEAL (its SHA-256: the codec's keys, the
     tally's, the kernel's); eve.net.blobs routes a seal to its store address through the handle's route index (cfg
     :routes, learned from the trailers of the blobs it believed and the blobs it wrote);
   - deref: the broker's deref (its lease held), with the skeleton the last writer named; when its root key is the
     one the handle last read or wrote, nothing more. Else the snapshot's entries are diffed against the handle's,
     the skeleton's blocks taken in (one batch per 32), and each changed collection read from its root key — eve's
     own read fetches the tree level by level (only the blocks the handle lacks; each checked against its key, the
     tree checked canonical, decode-rec); a host's :tree (ValueScript: vs.atom) opens it and reads each block as it is
     used, through its own collections;
   - swap!: f's value cut against the handle's record of the value it replaces: an unchanged entry keeps its root key,
     a changed collection images only its changed paths (eve.net.codec/encode-rec); the blocks are HEADed and the
     missing PUT, beside the snapshot and a GRFT V3 graft whose branch and retired lists are the blocks a walk enters
     down the changed paths (FORMAT.md §2.9); then the CAS (old key, new key, blob, count, graft, skeleton, retired
     keys: the old root blob and the blocks the handle's tally lets go); a 409 backs off — 10 ms × 2^attempt, capped
     at 2 s, × (0.5 + a draw from the seeded PRNG) — and retries, at most 50 attempts; a 403 throws once, the handle
     usable after. NAMED LIMIT: a plain Clojure value records no reads, so a winner's graft never spares the backoff
     here (VS's kernel tracks a read Bloom: P7);
   - a watch push (on-push!) takes the pushed skeleton's blocks in ahead of the next deref;
   - a BLOCK ROOT (cfg :root :block): the value is one tree and the root its root block — the root blob that block's
     stored blob, the root key its reference — for a claim-gated atom (atom.broker's Coordinator on an aegis domain).
     Its swap's graft lists ARE the region opening the gate verifies (aegis/docs/chat-peer/U2-REGION-OPENING.md §2a):
     cfg :claim, given them with their images and both roots' seals, answers the bytes the CAS carries as `aegis`.
     cfg :stamp answers the root's ExtCID v3 own header (256 bytes): the root blob is then a STAMPED ROOT
     (eve.net.route: header ‖ body ‖ routes ‖ count ‖ 3), the header a region of the root block, outside its seal and
     inside its address; a reader's (root-header ra) answers it from the root blob it read.

   CONSOLIDATION (trunk audit entries 1 + 4 + 7, Nov 14 2026): the handle is a host type (NetAtom) above
   Eve's atom contract — deref / swap! / reset! / compare-and-set! — with the step runner (eve.net.run) as
   its transport; the map-only value, the broker CAS protocol, the leases and the graft stay net's own.
   Scalars and keys are Eve's canonical trunk bytes; collections are the kernel's blocks (eve.net.codec), one
   blob per block. WATCHES: none yet — a named
   dependency on the trunk watch-surface build (eve.atom's lane: notify on every successful swap, flat
   delivery through the deref funnel); swap!'s success point below is the notify site when it lands. This
   namespace does not re-implement watches.

   The wire and store exchanges are STEPS (eve.net.run), run over the handle's platform — by default the host's own
   (eve.net.platform: a Clojure-like host plugs in its http adapter, adapters/http, and gets the rest from eve). Every
   operation is synchronous on every host: deref and swap! answer the value, never a promise. Config: eve.net.wire's {:endpoint :domain-id :atom-id :api-key}, plus :gak to encrypt (eve.net.blobs)."
  (:refer-clojure :exclude [deref swap! reset! compare-and-set!])
  (:require [eve.net.run :as r]
            [eve.net.wire :as wire]
            [eve.net.blobs :as blobs]
            [eve.net.snapshot :as snap]
            [eve.net.codec :as codec]
            [eve.net.graft :as graft]
            [eve.net.route :as route]
            [eve.net.platform :as platform]
            [eve.net.bytes :as b]
            [eve.read-region :as rr]
            [eve.crypto :as prim]
            [eve.host]
            [eve.type-readers]
            [eve.deftype-proto.macros :as eve]))

(def MAX-RETRIES 50)
(def BASE-JITTER-MS 10)
(def MAX-JITTER-MS 2000)
(def LEASE-RENEW-AFTER-MS 40000)

(declare deref swap! reset! compare-and-set! learn-skeleton!)

(eve/host-deftype NetAtom [cfg platform state]
  clojure.lang.IDeref
  (deref [this] (deref this))
  clojure.lang.IAtom
  (swap [this f] (swap! this (fn [v] (f v))))
  (swap [this f a] (swap! this (fn [v] (f v a))))
  (swap [this f a b] (swap! this (fn [v] (f v a b))))
  (swap [this f a b more] (swap! this (fn [v] (apply f v a b more))))
  (compareAndSet [this old new] (compare-and-set! this old new))
  (reset [this new] (reset! this new)))

(defn remote-atom
  "a handle on the network atom cfg names, its effects run over the host's platform (eve.net.platform: its http and
   process adapters) or the platform given. The handle is a NetAtom: it answers the host atom interfaces
   (IDeref / IAtom) and the fns of this namespace (deref, swap!, reset!, compare-and-set!, cached, renew!,
   release!). Its state: the value and root key it last read or wrote, its lease, the snapshot entries it
   holds (each collection entry's image key is that entry's digest) and the images it counted."
  ([cfg] (remote-atom cfg (platform/platform)))
  ([cfg platform]
   (NetAtom. (blobs/with-routes cfg) platform
             (atom {:value nil :root-key nil :epoch 0 :lease-id nil :lease-at 0 :imgs {} :counts {} :skel []
                    :entries nil
                    :rng (r/rng (or (:seed platform) 1))}))))

(defn- run [ra step] (r/run (.-platform ^NetAtom ra) step))
(defn- now [ra] ((or (:now-ms (.-platform ^NetAtom ra)) (fn [] 0))))
(defn- st [ra] (clojure.core/deref (.-state ^NetAtom ra)))
(defn- st! [ra f & args] (apply clojure.core/swap! (.-state ^NetAtom ra) f args))

;; ── the snapshot (VSNP) of a map, and back: eve.net.snapshot's, which every client of the atom shares ─────────────

(def snapshot "{:blob :key :blocks} of a map (eve.net.snapshot/snapshot)" snap/snapshot)

;; ── the fetch walk's seen-set: key folds, not keys (merkle plan §6/§8.2, Phase 7) ────────────────────────────────
;; The walk only ever asks membership of `reached`, but keyed by the 64-char hex block keys the set retained
;; ~118 B/key at 100k keys (measured, merkle-phase7 probe 1). This set keeps a 52-bit fold of each key — its
;; first 13 hex chars, a number exact as a JVM long and as a JS double, so every host folds a key to the same
;; value — in an open-addressed host array. Measured (probes 1/1b, the plan §8.2 interning row): 12.8 B/entry at
;; load factor 0.625 with membership flat against the 0.5 table; the add path grows at 0.6 into twice the
;; count, so at rest the table holds 13–16 B/entry. A fold collision can only make the walk skip a subtree
;; whose blocks it then cannot decode — loud, never a wrong value (fetched blocks are checked against their
;; keys); at 100k keys the chance per walk is ~1e-6. No false negatives: a key's fold enters at the level that
;; first names it. The array is the state, threaded by the walk like the set it replaces — it lives exactly as
;; long as the walk (or the step's answer), never longer.

;; The seen-set names no host (adapters/README.md, "eve is portable"; eve/scripts/check-host-leak): the array is eve.host's
;; long-array / aget / aset / alength, which each adapter expands to its core's, and the fold reads the hex digits
;; through eve.net.bytes/hex-value — 13 digits, 52 bits, exact as a long and as a double. (merkle-phase7 wrote
;; the same six forms as reader conditionals, conditionals 0 -> 6 over eve/.host-leak's baseline; M0, 2026-10-25.)
(defn- key-fold
  "the first 13 hex chars of a block key, as a number (52 bits)"
  [k]
  (reduce (fn [acc c] (+ (* acc 16) (b/hex-value c))) 0 (subs k 0 13)))

(defn- seen-cap [seen] (eve.host/alength ^longs (:slots seen)))

(defn- seen-at
  "slot i's fold, 0 when empty — a fresh long-array holds nil, not 0, on ClojureScript (its long-array fills with its
   init value, nil when none is given): read as 0, or a probe of an empty set never ends (measured: a page's first
   read of a network atom with blocks hung in seen-slot)"
  [^longs slots i]
  (or (eve.host/aget slots i) 0))

(defn- seen-put! [^longs slots i v] (eve.host/aset slots i (eve.host/long v)))

(defn- seen-slot
  "the slot of fold f in slots — the fold's own, or the empty slot it would take"
  [slots cap f]
  (loop [i (int (mod f cap))]
    (let [v (seen-at slots i)]
      (if (or (zero? v) (= v f)) i (recur (int (mod (inc i) cap)))))))

(defn empty-reached
  "a fresh seen-set for a fetch walk (value-step answers one)"
  []
  {:slots (eve.host/long-array 1024) :n 0})

(defn reached?
  "is block key k in a fetch walk's seen-set (the :reached a step answers)?"
  [seen k]
  (let [slots (:slots seen)
        f (inc (key-fold k))]
    (= f (seen-at slots (seen-slot slots (seen-cap seen) f)))))

(defn- seen-grow
  "seen rehashed into twice its count of slots (the load factor back to ~0.5)"
  [seen]
  (let [old (:slots seen)
        ocap (seen-cap seen)
        ncap (max 1024 (* 2 (:n seen)))
        slots (eve.host/long-array ncap)]
    (loop [i 0]
      (when (< i ocap)
        (let [v (seen-at old i)]
          (when-not (zero? v) (seen-put! slots (seen-slot slots ncap v) v)))
        (recur (inc i))))
    (assoc seen :slots slots)))

(defn see-all
  "a fetch walk's seen-set with every key of ks folded in"
  [seen ks]
  (reduce (fn [seen k]
            (let [seen (if (< 0.6 (/ (inc (:n seen)) (seen-cap seen))) (seen-grow seen) seen)
                  slots (:slots seen)
                  f (inc (key-fold k))
                  i (seen-slot slots (seen-cap seen) f)]
              (if (zero? (seen-at slots i))
                (do (seen-put! slots i f) (update seen :n inc))
                seen)))
          seen ks))

;; ── the tree: every block its own blob under its key (eve.net.codec, WIRE.md §7) ─────────────────────────────────
;; A collection entry names its root block by content (eve.net.snapshot: the kernel's 64-byte slot). The host decides
;; how a value is read from its blocks and how a value is cut into them — the platform's :tree, a map of
;;   :open    (fn [cfg key] value)  — the collection whose root block is under key, read by the host's own collections
;;            (ValueScript: the kernel's slot resolve, each block faulted by key when first read: vs.atom)
;;   :encode  (fn [v rec0 held?] {:key :rec :blocks}) — v's root key and the blocks of its changed paths (held? names
;;            the blocks the handle's tally counts: in the store already, never imaged again)
;;   :image   (fn [key] image-or-nil) — the image of a block the host holds
;;   :hydrate (fn [cfg keys] n) — the skeleton's blocks taken in ahead of use, one batch per 32
;; — or, with none, eve's own: the codec's record encode (encode-rec: only the changed paths imaged against the record
;; of the value replaced) and a read of the whole tree, level by level, each block checked against its key and the tree
;; checked canonical (decode-rec) before its value is trusted.

(defn- tree-of [ra] (:tree (.-platform ^NetAtom ra)))

(defn- block-root?
  "is the atom a BLOCK ROOT (cfg :root :block): its value one tree whose root block is the root — the root blob that
   block's stored blob, the root key its reference — rather than a VSNP snapshot of top-level entries (the default)"
  [ra]
  (= :block (:root (.-cfg ^NetAtom ra))))

(defn- fetch-tree-step
  "a step answering imgs with every block the keys reach that it lacks: one presign batch and its GETs per level (each
   checked against its key by eve.net.blobs), the next level the keys the level's images name. A block in done (a tree
   the handle already holds whole: its tally) is not walked into"
  [cfg keys imgs done]
  (letfn [(level [ks imgs seen]
            (let [ks (vec (distinct (remove (fn [k] (or (contains? seen k) (contains? done k))) ks)))
                  want (filterv (fn [k] (not (contains? imgs k))) ks)
                  seen (into seen ks)
                  next! (fn [imgs] (level (mapcat (fn [k] (codec/child-keys (get imgs k))) ks) imgs seen))]
              (cond (empty? ks) (r/done imgs)
                    (empty? want) (next! imgs)
                    :else (r/then (blobs/fetch-blocks cfg want) (fn [got] (next! (merge imgs got)))))))]
    (level keys imgs #{})))

(defn- hydrate-step
  "a step answering imgs with the skeleton's blocks keys (eve's own read: fetched; a host's :tree: taken in by its
   :hydrate, imgs as they were)"
  [ra keys imgs]
  (if-let [t (tree-of ra)]
    (do (when (seq keys) ((:hydrate t) (.-cfg ^NetAtom ra) keys)) (r/done imgs))
    (let [want (vec (distinct (remove (fn [k] (contains? imgs k)) keys)))]
      (if (empty? want) (r/done imgs) (r/fmap (blobs/fetch-blocks (.-cfg ^NetAtom ra) want) (fn [got] (merge imgs got)))))))

;; ── the tally: who holds a block (docs/memory-model.md's THE TALLY, over the blocks a handle knows) ───────────────────
;; :counts {key [n kids]} — n the references the handle has counted to the block (its parents' slots, an entry's slot),
;; kids the keys its image named when it was first counted (nil when the handle had no image of it then: its children
;; were never counted through it, and are never dropped through it). A swap holds the new entries' roots first, then
;; drops the old ones': a block whose count reaches zero is unreachable from the new value — its key goes to the CAS's
;; retired keys, which the broker queues at the new epoch. Exact for a handle that read the whole tree (eve's own read);
;; a host reading lazily knows the blocks it read, so a block below a part never read is never retired by it.

(defn- hold
  "[counts fresh]: every key of ks held once more — a key counted for the first time holds its image's children"
  [counts image-of ks]
  (loop [stack (vec ks) counts counts fresh []]
    (if (empty? stack)
      [counts fresh]
      (let [k (peek stack) stack (pop stack) [n kids] (get counts k [0 nil])]
        (if (zero? n)
          (let [kids (when-let [img (image-of k)] (codec/child-keys img))]
            (recur (into stack kids) (assoc counts k [1 kids]) (conj fresh k)))
          (recur stack (assoc counts k [(inc n) kids]) fresh))))))

(defn- let-go
  "[counts gone]: every key of ks held once less — a key no longer held lets go of the children it holds"
  [counts ks]
  (loop [stack (vec ks) counts counts gone []]
    (if (empty? stack)
      [counts gone]
      (let [k (peek stack) stack (pop stack) e (get counts k)]
        (cond (nil? e) (recur stack counts gone)
              (= 1 (first e)) (recur (into stack (second e)) (dissoc counts k) (conj gone k))
              :else (recur stack (assoc counts k [(dec (first e)) (second e)]) gone))))))

;; ── the region opening's lists (FORMAT.md §2.9): the blocks a walk enters down the changed paths ─────────────────────
;; Both trees walked level by level from their roots, a block both name at a level entered by neither side: the new
;; side's blocks entered are the graft's branch, the old side's its retired. A block entered on both sides (the same
;; block a level apart: a vector's trie grew) is entered by neither.

(defn- path-diff
  "[branch retired] between old-roots and new-roots, kids-of a key's children (none for a block not held)"
  [kids-of old-roots new-roots]
  (loop [nb (set new-roots) no (set old-roots) bs #{} rs #{}]
    (let [same (filter nb no)
          nb (reduce disj nb same)
          no (reduce disj no same)]
      (if (and (empty? nb) (empty? no))
        [(vec (sort (remove rs bs))) (vec (sort (remove bs rs)))]
        (recur (set (mapcat kids-of nb)) (set (mapcat kids-of no)) (into bs nb) (into rs no))))))

;; ── the skeleton (WIRE.md §4; VSv1 phase 4): the branch blocks a reader takes in ahead of use ──────────────────────
;; Breadth first from the entries' roots: a map root and its HAMT nodes are walked into (the collections they hold
;; included), a vector's or a list's root is named and not walked into (their nodes are read as they are used), a value
;; block is never named. At most SKEL-MAX keys, the top levels first.

(def SKEL-MAX "the most keys a skeleton names (4 KB of SHAs)" 128)

(defn- skeleton-walk
  "out with the skeleton keys of the trees under roots added breadth first (a key already in out is walked through, not
   named again), following only the keys follow? admits; image-of a key's image (nil: not walked into)"
  [image-of roots follow? out]
  (loop [level (vec (distinct (filter follow? roots))) seen #{} out out named (set out)]
    (if (or (empty? level) (>= (count out) SKEL-MAX))
      out
      (let [[out seen nxt named]
            (reduce (fn [[out seen nxt named] k]
                      (if (contains? seen k)
                        [out seen nxt named]
                        (let [img (image-of k) kind (when img (codec/block-kind img)) seen (conj seen k)
                              out' (if (contains? named k) out (conj out k))]
                          (case kind
                            (:map-root :node) [out' seen (into nxt (filter follow? (codec/child-keys img))) (conj named k)]
                            (:vec-root :list-root) [out' seen nxt (conj named k)]
                            [out seen nxt named]))))
                    [out seen [] named] level)]
        (recur nxt seen out named)))))

(defn- skeleton
  "the skeleton keys of the trees under roots, image-of a key's image (nil: not walked into): first the swap's changed
   path — the blocks of path (the swap's branch) the walk reaches through blocks of path — then the rest breadth first,
   at most SKEL-MAX. A reset's path is its whole tree, so its skeleton is the plain breadth-first one; a swap's puts the
   blocks it replaced first, so a peer taking the push in reads the changed entry with no GET (WIRE.md §4)"
  ([image-of roots] (skeleton image-of roots nil))
  ([image-of roots path]
   (let [p (set path)
         first-pass (if (seq p) (skeleton-walk image-of roots (fn [k] (contains? p k)) []) [])]
     (vec (take SKEL-MAX (skeleton-walk image-of roots (fn [_] true) first-pass))))))

;; ── the handle's record of the value: its snapshot entries, a collection's by its root key ───────────────────────────
;; :entries {map key → {:kb :vb :sk :key :rec :val}} — the entry's key and value serial forms (:kb, :vb; the sort key
;;          XXH3-128(kb) as :sk), a collection entry's root key (:key, nil for a scalar), its codec record (:rec: eve's
;;          own read and write; nil under a host's :tree) and the value itself (:val);
;; :imgs    {key → image} the blocks eve's own read holds (every block of the value), none under a host's :tree;
;; :counts  the tally above; :skel the skeleton's keys.

(defn- collection? [v] (or (map? v) (vector? v) (set? v) (seq? v)))

(defn- encode-entry
  "the entry record of k → v, against the held entries: an unchanged value keeps its record (no imaging, no hashing);
   a changed collection is cut into blocks against the record of the value it replaces — only its changed paths
   imaged (:blocks) — its root key the slot's; a scalar is its trunk bytes inline"
  [ra held k v]
  (let [h (get held k)]
    (if (and h (= v (:val h)))
      h
      (let [kb (snap/trunk-bytes k)
            sk (b/hex (prim/xxh3-128 kb))]
        (if (collection? v)
          (let [{:keys [key rec blocks local bands]} (if-let [t (tree-of ra)]
                                                 ((:encode t) v (:rec h) (fn [x] (contains? (:counts (st ra)) x)))
                                                 (let [[r acc att] (codec/encode-rec v (:rec h))]
                                                   {:key (codec/rec-key r) :rec r :blocks acc :bands (blobs/attested-bands att)}))]
            {:kb kb :vb (snap/slot key) :sk sk :key key :rec rec :val v :blocks blocks :local local :bands bands})
          {:kb kb :vb (snap/trunk-bytes v) :sk sk :key nil :rec nil :val v})))))

(defn- image-fn
  "a key → its image: the images held (and given), else the host's"
  [ra imgs]
  (let [t (tree-of ra)]
    (fn [k] (or (get imgs k) (when t ((:image t) k))))))

(defn- sync-step
  "a step answering the handle's state for the value the broker's deref dr names, from the state s the handle holds:
   the snapshot's entries diffed against the handle's; the skeleton taken in; each changed collection entry read
   from its root key (eve's own read: the whole tree fetched — only the blocks the handle lacks — checked canonical and
   decoded; a host's :tree: opened, its blocks read as used); the tally moved from the old roots to the new"
  [ra dr s]
  (let [cfg (.-cfg ^NetAtom ra)
        t (tree-of ra)
        blob (:root-body dr)
        raw (if (and (b/nonempty? blob) (<= 8 (b/bcount blob))) (snap/unframe blob) [])
        held (or (:entries s) {})
        held-by-kb (into {} (map (fn [[k e]] [(:kb e) k]) held))
        parsed (mapv (fn [[kb vb]] {:kb kb :vb vb :k (snap/trunk-value kb) :x (snap/unserialize vb)}) raw)
        changed (filterv (fn [{:keys [kb vb]}]
                           (let [hk (held-by-kb kb) h (and hk (get held hk))]
                             (not (and h (= vb (:vb h))))))
                         parsed)
        now-kbs (set (map :kb parsed))
        removed (filterv (fn [[_ e]] (not (contains? now-kbs (:kb e)))) held)
        roots (keep (fn [{:keys [x]}] (when (snap/by-content? x) (second x))) changed)
        skel (learn-skeleton! cfg (:skeleton-blob dr))]
    (r/then (hydrate-step ra skel (or (:imgs s) {}))
            (fn [imgs]
              (r/then (if t (r/done imgs) (fetch-tree-step cfg roots imgs (or (:counts s) {})))
                      (fn [imgs]
                        (let [get-block (fn [k] (or (get imgs k) (throw (ex-info "eve.net.atom: a block not fetched" {:key k}))))
                              read1 (fn [{:keys [kb vb k x]}]
                                      (let [sk (b/hex (prim/xxh3-128 kb))]
                                        (if (snap/by-content? x)
                                          (let [rk (second x)
                                                [v rec] (if t
                                                          [((:open t) cfg rk) nil]
                                                          (codec/decode-rec (b/unhex rk) get-block (blobs/attest-of cfg)))]
                                            [k {:kb kb :vb vb :sk sk :key rk :rec rec :val v}])
                                          [k {:kb kb :vb vb :sk sk :key nil :rec nil :val x}])))
                              fresh-entries (into {} (map read1 changed))
                              gone-ks (set (map first removed))
                              old-roots (keep (fn [[k e]] (when (or (gone-ks k) (contains? fresh-entries k)) (:key e))) held)
                              entries (into {} (concat (remove (fn [[k _]] (or (gone-ks k) (contains? fresh-entries k))) held)
                                                       fresh-entries))
                              [counts _] (hold (or (:counts s) {}) (image-fn ra imgs) (keep :key (vals fresh-entries)))
                              [counts _] (let-go counts old-roots)
                              value (into {} (map (fn [[k e]] [k (:val e)])) entries)]
                          (r/done {:value value :entries entries :counts counts :skel skel
                                   :imgs (if t {} (select-keys imgs (keys counts)))}))))))))

;; ── a block root (cfg :root :block) ──────────────────────────────────────────────────────────────────────────────
;; The value is ONE tree (a map, vector, set or list) and the atom's root is its root block: the root blob is that
;; block's stored blob (its image ‖ the routes of its children, WIRE.md §5) and the root key its reference (the blob's
;; XXH3-128 ‖ the image's SHA-256, the seal every parent slot and every claim names). A claim-gated atom (atom.broker's
;; Coordinator on an aegis domain, aegis/docs/chat-peer IMPL-PLAN D2) is one: the gate opens the tree at the paths a
;; write changed, and that region is the swap's graft (U2-REGION-OPENING.md §2a). The handle keeps one entry, ::root
;; {:key seal :rec :val}, in :entries, so the lease, the tally and the skeleton are the snapshot kind's.

(defn- block-sync-step
  "sync-step for a block root: the tree read from the root seal (eve's own read: fetched whole, only the blocks the handle
   lacks, the root block from the deref; a host's :tree: opened, its blocks read as used), the tally moved from the old
   root to the new"
  [ra dr s]
  (let [cfg (.-cfg ^NetAtom ra)
        t (tree-of ra)
        rk (:root-key dr)
        seal (when (some? rk) (route/ref-seal rk))
        old (get (:entries s) ::root)
        skel (learn-skeleton! cfg (:skeleton-blob dr))]
    (if (nil? seal)
      (r/done {:value nil :entries {} :counts {} :skel [] :imgs {} :header nil})
      (do
        ;; the root block's own route is its address (its trailer named its children's: checked-root learned them)
        (blobs/learn! cfg [[seal (route/ref-address rk)]])
        (r/then (hydrate-step ra skel (cond-> (or (:imgs s) {}) (and (not t) (:root-body dr)) (assoc seal (:root-body dr))))
                (fn [imgs]
                  (r/then (if t (r/done imgs) (fetch-tree-step cfg [seal] imgs (or (:counts s) {})))
                          (fn [imgs]
                            (let [get-block (fn [k] (or (get imgs k) (throw (ex-info "eve.net.atom: a block not fetched" {:key k}))))
                                  [v rec] (if t [((:open t) cfg seal) nil] (codec/decode-rec (b/unhex seal) get-block (blobs/attest-of cfg)))
                                  same? (= seal (:key old))
                                  [counts _] (if same? [(or (:counts s) {}) nil] (hold (or (:counts s) {}) (image-fn ra imgs) [seal]))
                                  [counts _] (if (or same? (nil? (:key old))) [counts nil] (let-go counts [(:key old)]))]
                              (r/done {:value v :entries {::root {:key seal :rec rec :val v}} :counts counts :skel skel
                                       :imgs (if t {} (select-keys imgs (keys counts)))
                                       :header (:root-header dr)}))))))))))

(defn- release-lease! [ra lease-id]
  (when lease-id (run ra (wire/release-reader (.-cfg ^NetAtom ra) lease-id))))

(defn- old-root?
  "does the broker's deref name a root this reader cannot read: a root key that is not a v2 reference (64 hex: written
   before the 2026-12-07 break), a root blob with no route trailer, or a snapshot holding a 256-byte reference (written
   before the per-block layout) — an atom written so restarts at genesis"
  [ra dr]
  (let [k (:root-key dr) blob (:root-blob dr)]
    (boolean
     (or (and (some? k) (not (route/ref? k)))
         (and (b/nonempty? blob)
              (let [body (try (route/body-of blob) (catch #?(:clj Exception :cljs :default) _ nil))]
                (or (nil? body) (and (not (block-root? ra)) (snap/old-references? body)))))))))

(defn- checked-root
  "dr with :root-body, the snapshot its root key names — THE SEAL IS THE CHECK (WIRE.md §2: a broker need not check
   that new_key names root_blob; a reader does). A root blob the deref carries is believed iff its XXH3-128 is the root
   key's address and its body's SHA-256 the root key's seal; a root key the deref names without its blob is fetched
   from the store by its address (checked the same way). Either way the routes of the snapshot's collection roots are
   learned from its trailer. A root that fails throws: the reader never decodes a root its key does not name (J7); a
   root key written before the 2026-12-07 break throws {:type :old-format}"
  [ra dr]
  (let [cfg (.-cfg ^NetAtom ra) k (:root-key dr) blob (:root-blob dr)
        ;; the seals the root body names: a snapshot's entries' roots, or (a block root) the block's children
        kids (if (block-root? ra) codec/child-keys snap/kids)]
    (cond
      (nil? k) dr
      (not (route/ref? k))
      (throw (ex-info (str "eve.net.atom: the root key " k " is not a v2 reference (written before the 2026-12-07 break): restart this atom at genesis")
                      {:type :old-format :root-key k}))
      (b/nonempty? blob) (assoc dr :root-body (blobs/believe-ref cfg k blob kids) :root-header (route/header-of blob))
      (block-root? ra)
      ;; a block root's whole blob: a stamped root's own header is a region of it (eve.net.route STAMPED)
      (let [bs (get (run ra (blobs/fetch-ref-blobs cfg [k] kids)) k)]
        (assoc dr :root-body (route/body-of bs) :root-header (route/header-of bs)))
      :else (assoc dr :root-body (get (run ra (blobs/fetch-refs cfg [k] kids)) k)))))

(defn- learn-skeleton!
  "the seals of a SKEL blob's references, each reference's route learned"
  [cfg sblob]
  (let [refs (snap/skeleton-refs sblob)]
    (blobs/learn! cfg (map (fn [[a sl]] [sl a]) refs))
    (mapv second refs)))

(defn- load!
  "the broker's deref (its lease held), then the handle's entries brought to the value it names — nothing fetched
   or decoded when it is the value the handle last read or wrote (the same root key: the snapshot names the
   value whole). blind? (reset!): a root this reader cannot read — a 256-byte reference, written before the per-block
   layout — is not read: the handle holds nothing and the value is nil, so the write replaces it (the atom restarts at
   genesis; the broker has no delete)"
  ([ra] (load! ra false))
  ([ra blind?]
  (let [dr (run ra (wire/deref-atom (.-cfg ^NetAtom ra)))
        dr (if (and blind? (old-root? ra dr)) dr (checked-root ra dr))
        s (st ra)
        prev (:lease-id s)]
    ;; inside a `$` the lease it replaces is let go when the region exits, with the others the region holds
    (when (and prev (not= prev (:lease-id dr)))
      (when-not (rr/on-exit! (fn [] (release-lease! ra prev)))
        (release-lease! ra prev)))
    (st! ra assoc :lease-id (:lease-id dr) :lease-at (now ra) :epoch (:epoch dr))
    (cond
      (and (:entries s) (= (:root-key dr) (:root-key s)))
      {:dr dr :value (:value s)}

      (and blind? (old-root? ra dr))
      (do (st! ra assoc :entries nil :imgs {} :counts {} :skel [] :value nil :root-key nil)
          {:dr dr :value nil})

      :else
      (let [t (run ra (if (block-root? ra) (block-sync-step ra dr s) (sync-step ra dr s)))]
        (st! ra merge t {:root-key (:root-key dr)})
        {:dr dr :value (:value t)})))))

;; collation (ET-3 merge): value-step is ET-3's public step (a gateway reads a writer's new value
;; through it); the MD-4 spine resolution of the section above dropped it — restored verbatim.
(defn value-step
  "the value a root blob names (its stored blob, believed by the caller: eve.net.gateway checks it against the CAS's
   new key): its snapshot's entries, every block their trees reach fetched (cache first; presigned GETs, routed by the
   blob's trailers, each checked against its seal), each tree checked canonical and decoded — a step answering {:value :cache
   :reached} (:reached a seen-set of the blocks the root reaches — key folds, not the keys; test a key with reached? — a
   gateway reads a writer's new value this way: eve.net.gateway)"
  [cfg blob cache]
  (let [cfg (blobs/with-routes cfg)
        body (when (b/nonempty? blob)
               (let [[body addrs] (route/split blob)]
                 (blobs/learn! cfg (route/learned (snap/kids body) addrs))
                 body))
        entries (if (and (b/nonempty? body) (<= 8 (b/bcount body))) (snap/unframe body) [])
        parsed (map (fn [[kb vb]] [(snap/trunk-value kb) (snap/unserialize vb)]) entries)
        roots (keep (fn [[_ v]] (when (snap/by-content? v) (second v))) parsed)]
    (r/then (fetch-tree-step cfg roots cache {})
            (fn [cache]
              (let [get-block (fn [k] (or (get cache k) (throw (ex-info "eve.net.atom: a block not fetched" {:key k}))))
                    value (into {} (map (fn [[k v]] [k (if (snap/by-content? v) (first (codec/decode-rec (b/unhex (second v)) get-block (blobs/attest-of cfg))) v)]) parsed))
                    reached (loop [ks (vec roots) seen #{}]
                              (if (empty? ks) seen
                                  (let [k (peek ks)]
                                    (if (contains? seen k) (recur (pop ks) seen)
                                        (recur (into (pop ks) (codec/child-keys (get cache k))) (conj seen k))))))]
                (r/done {:value value :cache cache :reached (see-all (empty-reached) reached)}))))))

(defn release!
  "releases the held lease, if any"
  [ra]
  (release-lease! ra (:lease-id (st ra)))
  (st! ra assoc :lease-id nil :lease-at 0)
  nil)

(defn deref
  "the atom's current value (a map; {} when empty), freshly read from the broker; the lease is held — inside a `$`
   (eve.alpha/$), until the region exits, when every lease its derefs took is released"
  [ra]
  (let [v (:value (load! ra))]
    (rr/hold! ra (fn []) (fn [] (release! ra)))
    v))

(defn cached "the value of the last deref / swap!, no network" [ra] (:value (st ra)))

(defn renew!
  "renews the held lease when older than LEASE-RENEW-AFTER-MS (or force?): :renewed, :fresh, :none, or :lost (the broker
   does not know it — production's Worker has no renew route: the lease is released, best-effort)"
  ([ra] (renew! ra false))
  ([ra force?]
   (let [{:keys [lease-id lease-at]} (st ra)
         t (now ra)]
     (cond
       (nil? lease-id) :none
       (and (not force?) (< (- t lease-at) LEASE-RENEW-AFTER-MS)) :fresh
       :else (if (= "ok" (:status (run ra (wire/renew-lease (.-cfg ^NetAtom ra) lease-id))))
               (do (st! ra assoc :lease-at t) :renewed)
               (do (release! ra) :lost))))))

;; ── writing ───────────────────────────────────────────────────────────────────────────────────────────────────────

(defn- snapshot-write-attempt!
  "attempt!'s write: new-value (f's answer for the value read as dr) cut per entry into blocks — only the changed
   paths imaged — uploaded (a HEAD first: the store keeps a block once) with the snapshot and the graft, and CASed with
   the skeleton; the tally moved from the old roots to the new, the blocks it lets go retired at the new epoch"
  [ra dr new-value]
  (let [s (st ra)
        _ (when-not (map? new-value)
            (throw (ex-info (str "eve.net.atom: the atom's value must be a map, not "
                                 (pr-str new-value))
                            {:type :not-a-map :value new-value})))
        t (tree-of ra)
        held (or (:entries s) {})
        entries (into {} (map (fn [[k v]] [k (encode-entry ra held k v)])) new-value)
        changed (filter (fn [[k e]] (not (identical? e (get held k)))) entries)
        upload (apply merge {} (map (fn [[_ e]] (:blocks e)) changed))
        ;; the records among them (a host's :encode names their bands; eve's own, encode-rec's attestations beside its
        ;; blocks): each stored as a RECORD blob, its band beside its image (eve.net.route kind 4)
        bands (apply merge {} (map (fn [[_ e]] (:bands e)) changed))
        imgs (merge (or (:imgs s) {}) upload)
        ;; a host's :encode names the new value's own blocks (:local), the ones its walk cut at and every block beneath
        ;; them: the tally holds the whole value written, not only what a reader in the slab adopted
        locals (keep (fn [[_ e]] (:local e)) changed)
        image-of (let [f (image-fn ra imgs)] (fn [k] (or (get imgs k) (some (fn [l] (l k)) locals) (f k))))
        ;; an old block's children are the ones the tally counted through it; a new block's, its image's
        kids-of (fn [k] (or (second (get (:counts s) k)) (if-let [img (image-of k)] (codec/child-keys img) [])))
        old-roots (keep (fn [[k e]] (when (and (:key e) (not (identical? e (get entries k)))) (:key e))) held)
        new-roots (keep (fn [[_ e]] (:key e)) changed)
        [counts born] (hold (or (:counts s) {}) image-of new-roots)
        [counts gone] (let-go counts old-roots)
        [branch path-retired] (path-diff kids-of old-roots new-roots)
        skel (skeleton image-of (keep :key (vals entries)) branch)
        entries (into {} (map (fn [[k e]] [k (dissoc e :blocks :local :bands)])) entries)
        cfg (.-cfg ^NetAtom ra)
        ;; every block routed bottom-up (a kept child by the route index), then the snapshot over its roots' routes, then
        ;; the graft: the stored blobs and their addresses (WIRE.md §7)
        routed (blobs/route-blocks! cfg upload bands)
        addr-of (fn [sl] (or (blobs/address-of cfg sl)
                             (throw (ex-info (str "eve.net.atom: no route for seal " sl) {:type :no-route :seal sl}))))
        body (snap/frame (map (fn [[_ e]] [(:kb e) (:vb e)]) (sort-by (fn [[_ e]] (:sk e)) entries)))
        blob (route/blob body (mapv addr-of (snap/kids body)))
        key (route/ref-of blob)
        raddr (route/ref-address key)
        old-key (:root-key dr)
        gbody (graft/encode {:old-root (when (route/ref? old-key) (route/ref-seal old-key))
                             :new-root (route/ref-seal key)
                             :epoch (or (:epoch dr) 0)
                             :timestamp-ms (now ra)
                             :branch branch
                             :blobs (vec (sort (keys upload)))
                             :retired path-retired})
        gblob (route/blob gbody [])
        gsha (route/ref-of gblob)
        gaddr (route/ref-address gsha)
        tree-blobs (into {} (map (fn [[_ {:keys [address blob]}]] [address blob])) routed)
        sblob (snap/skeleton-blob (mapv (fn [sl] [(addr-of sl) sl]) skel))
        put (run ra (blobs/upload-blobs cfg (assoc tree-blobs raddr blob) {gaddr gblob}))
        ;; what this CAS lets go, by store address: the root it replaces and that root's graft (a graft is the swap's,
        ;; superseded with its root), the blocks the tally lets go, and the blobs earlier attempts put that no root took
        ;; (orphans) and this value does not reach — never the new root, its graft, or a block the new value's tally holds
        ;; (two seals may share one blob: a map root and a set root of one body)
        orph (:orphans s)
        held-addrs (into #{} (keep (fn [sl] (blobs/address-of cfg sl))) (keys counts))
        mine? (fn [a] (or (= a raddr) (= a gaddr) (contains? held-addrs a)))
        ;; (a root written before the 2026-12-07 break, replaced unread by reset!: its root blob is under its 64-hex key)
        retired (vec (distinct (remove mine? (concat (cond (route/ref? old-key) [(route/ref-address old-key)]
                                                           (route/seal? old-key) [old-key])
                                                      (when-let [g (:graft-sha dr)] (when (route/ref? g) [(route/ref-address g)]))
                                                      (map addr-of (sort gone))
                                                      (:roots orph)
                                                      ;; (a lazy host's tally names only the blocks it read: a block it
                                                      ;; never counted may still be under the new root, so its orphan
                                                      ;; blocks are kept — a named leak; eve's own read counts them all)
                                                      (when-not t (:blocks orph))))))]
    (let [res (run ra
                   (wire/cas-root cfg
                                  {:old-key old-key
                                   :new-key key
                                   :root-blob blob
                                   :root-count (count new-value)
                                   :graft-sha gsha
                                   :skeleton-blob sblob
                                   :skeleton-sha (b/hex (prim/sha256 sblob))
                                   :retired-keys retired
                                   ;; the blobs the new root reaches that the old did not: a collecting broker refuses
                                   ;; the CAS when one was collected after this read (its HEAD may have seen it before
                                   ;; the delete — content addressing revives a retired block; WIRE.md §2)
                                   :blob-keys (vec (distinct (concat [raddr gaddr] (sort (keys tree-blobs)) (map addr-of born))))
                                   :read-seq (:read-seq dr)}))]
      (release! ra)
      (if (= "ok" (:status res))
        (do
          (st! ra assoc :epoch (:epoch res) :root-key key :value new-value :entries entries :counts counts :skel skel
               :imgs (if t {} (select-keys imgs (keys counts)))
               :orphans nil
               :last-swap {:branch branch :retired path-retired :blobs (vec (sort (keys upload))) :reclaimed (vec (sort gone))})
          {:status "ok" :value new-value})
        ;; a lost (or refused) CAS: the blobs this attempt PUT are orphans no root names — the next CAS that lands
        ;; retires them (the disk's lost CAS frees what its attempt allocated, jlog §3.4)
        (let [roots #{raddr gaddr}]
          (st! ra update :orphans (fn [o] {:roots (into (set (:roots o)) (filter roots put))
                                           :blocks (into (set (:blocks o)) (remove roots put))}))
          res)))))

(defn- block-write-attempt!
  "attempt!'s write for a block root: new-value (one tree) cut into blocks against the record of the value it replaces —
   only the changed paths imaged — routed bottom-up and uploaded with the graft; the root blob is the root block's stored
   blob and the root key its reference. The graft's lists are the blocks a walk enters down the changed paths, new side
   (branch) and old (retired), and THE REGION OPENING is those blocks with their images (U2-REGION-OPENING.md §2a). When
   cfg names a :claim fn, the CAS carries its answer as :aegis — (claim {:old-value :new-value :old-key :new-key
   :old-seal :new-seal :epoch :branch :retired :opening}) → bytes, :opening {seal bytes} over branch ∪ retired (the
   roots included: the new root is in branch, the old in retired), each block's bytes those its seal covers (its image;
   a record's image ‖ band); a block the handle holds no image of throws, never a partial opening. A record (a host's
   :encode names its band in :bands) is stored as a RECORD blob (eve.net.route kind 4). When cfg names a :stamp fn,
   (stamp {:old-value :new-value :old-key :old-seal :new-seal :epoch}) → the root's own header (256 bytes), and the
   root blob is the stamped root (eve.net.route/stamped-blob): the key's address covers the header, its seal does not"
  [ra dr new-value]
  (let [s (st ra)
        _ (when-not (collection? new-value)
            (throw (ex-info (str "eve.net.atom: a block root's value must be a collection, not " (pr-str new-value))
                            {:type :not-a-collection :value new-value})))
        t (tree-of ra)
        old (get (:entries s) ::root)
        {nseal :key rec :rec upload :blocks local :local bands :bands local-band :local-band}
        (if t
          ((:encode t) new-value (:rec old) (fn [x] (contains? (:counts s) x)))
          (let [[r acc att] (codec/encode-rec new-value (:rec old))]
            {:key (codec/rec-key r) :rec r :blocks acc :bands (blobs/attested-bands att)}))
        oseal (:key old)
        imgs (merge (or (:imgs s) {}) upload)
        image-of (let [f (image-fn ra imgs)] (fn [k] (or (get imgs k) (when local (local k)) (f k))))
        kids-of (fn [k] (or (second (get (:counts s) k)) (if-let [img (image-of k)] (codec/child-keys img) [])))
        changed? (not= oseal nseal)
        old-roots (if (and changed? (some? oseal)) [oseal] [])
        new-roots (if changed? [nseal] [])
        [counts born] (hold (or (:counts s) {}) image-of new-roots)
        [counts gone] (let-go counts old-roots)
        [branch path-retired] (path-diff kids-of old-roots new-roots)
        skel (skeleton image-of [nseal] branch)
        cfg (.-cfg ^NetAtom ra)
        old-key (:root-key dr)
        ;; a stamped root: its own header, a region of the root blob (eve.net.route STAMPED) — the root is routed here,
        ;; never under the plain kind
        header (when-let [stamp (:stamp cfg)]
                 (stamp {:old-value (:value s) :new-value new-value :old-key old-key :old-seal oseal :new-seal nseal
                         :epoch (or (:epoch dr) 0)}))
        routed (blobs/route-blocks! cfg (if header (dissoc upload nseal) upload) bands)
        ;; the bytes a block's seal covers: its image, ‖ its band for a record (FORMAT.md §2.6) — the band the encode
        ;; named, the host's for a block of the value written (:local-band) or one it holds (:band), or the band cfg's
        ;; band index holds for a record eve's own read believed or wrote
        band-of (fn [k] (or (get bands k)
                            (when local-band (local-band k))
                            (when-let [f (when t (:band t))] (f k))
                            (blobs/band-of-seal cfg k)))
        sealed-of (fn [k] (when-let [img (image-of k)] (if-let [bd (band-of k)] (b/join [img bd]) img)))
        addr-of (fn [sl] (or (blobs/address-of cfg sl)
                             (throw (ex-info (str "eve.net.atom: no route for seal " sl) {:type :no-route :seal sl}))))
        root-img (fn [] (or (image-of nseal) (throw (ex-info "eve.net.atom: no image of the root block" {:seal nseal}))))
        blob (cond
               header (let [img (root-img)] (route/stamped-blob header img (mapv addr-of (codec/child-keys img))))
               :else (or (:blob (get routed nseal))
                         (let [img (root-img)] (route/blob img (mapv addr-of (codec/child-keys img))))))
        raddr (route/address-hex blob)
        _ (when header (blobs/learn! cfg [[nseal raddr]]))
        ;; the seal, not the body's SHA: a set root's seal is its body's SHA-256 XOR 0xEE… (eve.net.route/seal-ok?)
        key (route/ref raddr nseal)
        gbody (graft/encode {:old-root oseal
                             :new-root nseal
                             :epoch (or (:epoch dr) 0)
                             :timestamp-ms (now ra)
                             :branch branch
                             :blobs (vec (sort (keys upload)))
                             :retired path-retired})
        gblob (route/blob gbody [])
        gsha (route/ref-of gblob)
        gaddr (route/ref-address gsha)
        tree-blobs (into {} (map (fn [[_ {:keys [address blob]}]] [address blob])) routed)
        sblob (snap/skeleton-blob (mapv (fn [sl] [(addr-of sl) sl]) skel))
        aegis (when-let [claim (:claim cfg)]
                (claim {:old-value (:value s) :new-value new-value :old-key old-key :new-key key
                        :old-seal oseal :new-seal nseal :epoch (or (:epoch dr) 0)
                        :branch branch :retired path-retired
                        :opening (into {} (map (fn [k] [k (or (sealed-of k)
                                                               (throw (ex-info (str "eve.net.atom: no image of " k " for the region opening")
                                                                               {:type :opening-incomplete :seal k})))]))
                                       (concat branch path-retired))}))
        put (run ra (blobs/upload-blobs cfg (assoc tree-blobs raddr blob) {gaddr gblob}))
        orph (:orphans s)
        held-addrs (into #{} (keep (fn [sl] (blobs/address-of cfg sl))) (keys counts))
        mine? (fn [a] (or (= a raddr) (= a gaddr) (contains? held-addrs a)))
        ;; the old root is a block of the old tree: the tally lets it go with the rest (gone); its graft is the swap's
        retired (vec (distinct (remove mine? (concat (when (route/ref? old-key) [(route/ref-address old-key)])
                                                      (when-let [g (:graft-sha dr)] (when (route/ref? g) [(route/ref-address g)]))
                                                      (map addr-of (sort gone))
                                                      (:roots orph)
                                                      (when-not t (:blocks orph))))))]
    (let [res (run ra
                   (wire/cas-root cfg
                                  (cond-> {:old-key old-key
                                           :new-key key
                                           :root-blob blob
                                           :root-count (count new-value)
                                           :graft-sha gsha
                                           :skeleton-blob sblob
                                           :skeleton-sha (b/hex (prim/sha256 sblob))
                                           :retired-keys retired
                                           :blob-keys (vec (distinct (concat [raddr gaddr] (sort (keys tree-blobs)) (map addr-of born))))
                                           :read-seq (:read-seq dr)}
                                    (some? aegis) (assoc :aegis aegis))))]
      (release! ra)
      (if (= "ok" (:status res))
        (do
          (st! ra assoc :epoch (:epoch res) :root-key key :value new-value :header header
               :entries {::root {:key nseal :rec rec :val new-value}} :counts counts :skel skel
               :imgs (if t {} (select-keys imgs (keys counts)))
               :orphans nil
               :last-swap {:branch branch :retired path-retired :blobs (vec (sort (keys upload))) :reclaimed (vec (sort gone))})
          {:status "ok" :value new-value})
        (let [roots #{raddr gaddr}]
          (st! ra update :orphans (fn [o] {:roots (into (set (:roots o)) (filter roots put))
                                           :blocks (into (set (:blocks o)) (remove roots put))}))
          res)))))

(defn- write-attempt!
  "attempt!'s write, by the atom's root kind: a VSNP snapshot of entries (the default), or a block root (cfg :root :block)"
  [ra dr new-value]
  (if (block-root? ra) (block-write-attempt! ra dr new-value) (snapshot-write-attempt! ra dr new-value)))

(defn root-header
  "a block root's own header (256 bytes) as the last deref / swap! read or wrote it — a region of the stamped root
   blob (eve.net.route STAMPED) — or nil (an unstamped root, or none yet)"
  [ra]
  (:header (st ra)))

(defn last-swap
  "what the handle's last committed swap changed: {:branch :retired} the region opening's lists (FORMAT.md §2.9: the
   blocks a walk enters down the changed paths, new side and old), :blobs the blocks it imaged, :reclaimed the blocks
   the tally let go (the CAS's retired keys besides the old root blob)"
  [ra]
  (:last-swap (st ra)))

(defn on-push!
  "a watch push (WIRE.md §6: {\"type\" \"root-changed\" \"root_key\" … \"skeleton_blob\" base64 …}) taken in: the
   skeleton's blocks the handle lacks fetched (or, under a host's :tree, taken in by it) ahead of the next deref. The
   skeleton keys it named"
  [ra msg]
  (let [skel (learn-skeleton! (.-cfg ^NetAtom ra) (some-> (get msg "skeleton_blob") b/from-b64))]
    (let [imgs (run ra (hydrate-step ra skel (or (:imgs (st ra)) {})))]
      (when-not (tree-of ra) (st! ra assoc :imgs imgs)))
    skel))

(defn- attempt!
  "one attempt: {:status \"ok\" :value v} · the broker's conflict · its denial. f's value is cut against the
   handle's record of the value it replaces (write-attempt!: only the changed paths imaged, every unchanged entry
   kept at its root key). The handle's record moves only when the CAS lands. A function that answers the very value it was given commits nothing: the attempt is a read
   (eve.thread's starved writer answers its value unchanged, then takes a turn — a no-op CAS would have to
   win the race it lost)"
  [ra f args blind?]
  (let [{:keys [dr value]} (load! ra blind?)
        new-value (apply f value args)]
    (if (identical? new-value value)
      (do
        (release! ra)
        {:status "ok" :value value})
      (write-attempt! ra dr new-value))))

(defn- jitter-ms [ra attempt]
  (let [base (min (* BASE-JITTER-MS (nth (iterate (fn [x] (* 2 x)) 1) (min attempt 20))) MAX-JITTER-MS)
        [d nxt] (r/next-double (:rng (st ra)))]
    (st! ra assoc :rng nxt)
    (* base (+ 0.5 d))))

(defn- commit!
  "attempt! until the CAS lands: retries conflicts, throws on a policy deny"
  [ra f args blind?]
  (loop [attempt 0]
    (when (>= attempt MAX-RETRIES)
      (throw (ex-info (str "swap! failed after " MAX-RETRIES " retries") {:type :retries-exhausted :attempts attempt})))
    (let [res (attempt! ra f args blind?)
          s (:status res)]
      (cond
        (= s "ok") (:value res)
        (= s "conflict") (do ((:sleep (.-platform ^NetAtom ra)) (jitter-ms ra attempt)) (recur (inc attempt)))
        (= s "denied") (throw (ex-info (str "swap! denied: " (or (:reason res) "policy rejected"))
                                       {:type :policy-denied :reason (:reason res) :detail (:detail res) :by (:by res)}))
        :else (throw (ex-info (str "swap!: unexpected CAS result " (pr-str s)) {:result res}))))))

(defn swap!
  "the new value after (apply f value args), committed on the broker; retries conflicts, throws on a policy deny.
   (The trunk watch build's notify site, when it lands, is this fn's success — see the ns docstring.)"
  [ra f & args]
  (commit! ra f args false))

(defn reset!
  "sets the value. The value it replaces is read first (swap!'s path: unchanged entries keep their root keys, the
   blocks let go are retired); a root this reader cannot read — a 256-byte reference, written before the per-block
   layout — is replaced unread: a reset! answers nothing about the old value, so the atom restarts at genesis in
   place. (MEASURED 2026-12-04, eve-db2: script-broker's demo atoms, written by an older codec, refused every reset!
   until VS carried this path as a local edit, vendor 1a259f1b455.)"
  [ra v]
  (commit! ra (fn [_] v) [] true))

(defn compare-and-set!
  "one CAS attempt, the atom contract's: true when the atom's current value is `old` and the write of `new`
   lands; false when the current value is not `old`, or when the broker's CAS conflicts (another writer
   won). No retries — swap! is the retrying form. The mechanism is net's own: a broker CAS by root key
   under the lease load! takes."
  [ra old new]
  (let [{:keys [dr value]} (load! ra)]
    (cond
      (not= value old) (do (release! ra) false)
      (identical? new value) (do (release! ra) true)
      :else (= "ok" (:status (write-attempt! ra dr new))))))
