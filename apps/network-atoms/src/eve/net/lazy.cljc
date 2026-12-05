(ns eve.net.lazy
  "THE NETWORK TIER — a network atom's value read just in time, as a function of its data structures (units U7, U8 and
   U9 of the network-atoms port plan, atom.broker docs/port-gap-closure/coordination/reports/
   model-migration-network-atoms-port-plan-2026-10-31.md §3; the operator, 2026-12-05: VSv1's mirror9 \"had the entire
   clojurians mirror'd, and as you browsed the pages the proactively prefetched next-leafs on the hamt, so that as the
   user scrolled the page, it materialzed off the blob store just in time, as a function of the data structures, and
   not an application level feature the app dev had to impl\").

   A collection entry the atom's snapshot names by a block-tree reference (eve.net.snapshot v4) is answered by deref
   as a LAZY collection: a map, set or vector whose blocks — eve.net.codec's, the kernel's layouts — are fetched from
   the store only when a read reaches them. The app calls get / nth / count / seq / contains?; nothing else.

     U7  FETCH ON MISS. deref fetches the snapshot alone (the broker's answer carries it). (get m k) walks the map's
         root, the bitmap nodes the key's hash slices name, and the value's block; (nth v i) the vector's root, the
         trie nodes i's digits name, the leaf (or the tail) and the element's block. A block the tier lacks is
         fetched by its key — the broker's presign, the GET DIRECT from the store (never a /blob/<sha> endpoint), the
         bytes checked against the key (eve.net.blobs: THE ADDRESS IS THE CHECK) — and held: a later read of it
         costs nothing. VSv1: 0621c9989:src/vs/eve/sio.js:614-640 (readChildAddr's miss hook).
     U8  SIBLING BATCHES. A miss fetches, in the same batch (one presign call, the GETs in flight together), every
         other block the missed block's PARENT names that the tier lacks — the parent's child slots, up to :siblings
         keys (default 32) with the missed one first. A node's children are a hamt node's child nodes and its entries'
         value blocks, a trie node's children, a leaf's elements' blocks (eve.net.codec/child-keys). VSv1:
         0621c9989:src/vs/eve/sio_net.js:199-238, 726-753 (_collectUnresolvedSiblings, fetchMissSync; SIBLING_SCAN_MAX
         32).
     U9  VECTOR LOOKAHEAD. An nth in chunk c (the 32 elements of one leaf) first makes sure chunks c .. c+:ahead
         (default 1) are in hand: their elements' blocks and the blocks under them, breadth first — one batch a ring,
         at most :ahead-depth rings (default 4) and :ahead-blocks blocks (default 1024) a call — so a scan reaching
         chunk c+1 finds it fetched while chunk c was read: about n/32 batches across n elements, each ahead of use. A
         chunk once rung is not walked again. eve.atom's prefetch-vec-range! (a3e59b835:eve.atom/src/eve/
         tiered_slab_net.cljc:1506-1552, wired at n%32==0 in vec.cljc:189-195) fetched the next 32 elements' value
         blocks; the rings go on down each element's own tree (a message map's node, then its strings), which is
         what the mirror's worker did by hand (0621c9989:src/clojurians/mirror/core-worker.js:184-240, 330-363:
         prefetchShas, fetchViewportShas and loadMore's two rings) — moved into the data structure.

   CONSUMING OPERATIONS (seq aside — a lazy map's seq walks its nodes as it is consumed, a lazy vector's runs nth
   across the indices) take the collection whole: =, hash, print, assoc / dissoc / conj realize it (every block of it
   fetched breadth first, one batch a level, then eve.net.codec/decode) and act on the plain value — eve.view's rule
   (its ViewMap: lookups read in place, consuming operations pack the subtree once).

   SYNCHRONOUS. A read answers its value, never a promise: a miss runs its batch through the platform (eve.net.run) and
   returns when every answer is in. On ValueScript the platform is vs.host's fetch (eve.http), which blocks the calling
   thread: in the browser the program runs in the page's Web Worker, the fetch is a frame to the page, the page runs
   fetch() and writes the answer into the worker's SharedArrayBuffer ring, and the worker's fd_read waits on it
   (Atomics.wait) — the page's thread is never blocked; fetch-all keeps up to 32 GETs in flight (vs.host/FETCH-ALL-LIMIT).

   THE TIER is one per handle (eve.net.atom/remote-atom): {:blocks {key image}} of every block fetched, shared by every
   value the handle's derefs answer — blocks are content-addressed and immutable, so an unchanged subtree read by one
   version is in hand for the next. NAMED LIMITS: the tier keeps what it fetched for the handle's life (no eviction);
   a lazy value read after its deref's lease is let go reads blocks the store still holds (the broker deletes none
   today: s3_delete is the port plan's U13); two threads missing the same block may fetch it twice (one fetcher for
   all threads is U10).

   THE TYPES. The lazy collections' shells are the host's: eve's own (host-deftype, below) by default; a host whose core
   reads its own deftypes' interfaces, not eve.core's protocols, passes its shells in the platform as :shells {:map f
   :set f :vec f}, each f of a tree's state (ValueScript: vs.net.lazy). Every shell answers ILazyTree, and the state's
   operations here are the whole of a shell's behaviour."
  (:require [eve.net.run :as r]
            [eve.net.blobs :as blobs]
            [eve.net.codec :as codec]
            [eve.type-readers]
            [eve.deftype-proto.macros :as eve]))

(def SIBLINGS "the most keys one miss's batch fetches (the missed block and its unresolved siblings)" 32)
(def AHEAD "chunks of 32 elements a vector read fetches ahead of the one it reads" 1)
(def AHEAD-DEPTH "rings (levels of the elements' trees) a lookahead fetches" 4)
(def AHEAD-BLOCKS "blocks one lookahead fetches at most" 1024)

(defprotocol ILazyTree
  (-tree [x] "the state of a lazy collection: {:tier :key :kind}"))

(defn lazy? "is x a lazy collection over a block tree" [x] (satisfies? ILazyTree x))
(defn root-key "the key of a lazy collection's root block" [x] (:key (-tree x)))
(defn kind "a lazy collection's kind: :map, :set or :vec" [x] (:kind (-tree x)))

;; ── the tier ─────────────────────────────────────────────────────────────────────────────────────────────────────

(declare default-shells)

(defn tier
  "a block tier over cfg's store (eve.net.wire's config; :siblings, :ahead, :ahead-depth and :ahead-blocks tune it),
   its fetches run over platform (eve.net.run's; its :shells, when given, are the host's lazy types)"
  [cfg platform]
  {:cfg cfg
   :platform platform
   :siblings (max 1 (or (:siblings cfg) SIBLINGS))
   :ahead (or (:ahead cfg) AHEAD)
   :ahead-depth (or (:ahead-depth cfg) AHEAD-DEPTH)
   :ahead-blocks (or (:ahead-blocks cfg) AHEAD-BLOCKS)
   :shells (or (:shells platform) (default-shells))
   :blocks (atom {})
   :rung (atom #{})
   :stats (atom {:batches 0 :gets 0})
   :journal (atom nil)})

(defn stats "{:batches :gets :held} — the tier's fetch batches and GETs so far, and the blocks it holds" [t]
  (assoc @(:stats t) :held (count @(:blocks t))))

(defn held? "does the tier hold the block under key k" [t k] (contains? @(:blocks t) k))

;; ── the read journal: which blocks a span of reads touched, and which of them it faulted in ─────────────────────
;; A swap's claim reads a few deep paths (a vector's tail, a set's membership, a roster key); a later write grafts
;; against the winner's root without re-running f only if it knows what f read (the read set, a Bloom's input) and
;; what it wrote. While a journal is open every block key a read reaches is noted under :read — held or fetched — and
;; every key fetched under :faulted (a subset of :read, or the lookahead's blocks beyond it). Keys are the blocks' SHA
;; keys; the journal is the tier's (one per handle), so two threads reading through one handle at once share it.

(defn journal!
  "opens the tier's read journal, empty; answers nil"
  [t]
  (reset! (:journal t) {:read #{} :faulted #{}})
  nil)

(defn journal
  "closes the tier's read journal and answers it: {:read #{key …} :faulted #{key …}} (nil when none was open)"
  [t]
  (let [j @(:journal t)] (reset! (:journal t) nil) j))

(defn- note! [t what ks]
  (when @(:journal t) (swap! (:journal t) (fn [j] (when j (update j what into ks))))))

(defn fetch!
  "fetches, in ONE batch, every key of ks the tier does not hold — one presign call, the GETs in flight together
   (eve.net.blobs/fetch-blocks: PARALLEL at a time), each checked against its key — and holds them; answers how many
   it fetched"
  [t ks]
  (let [held @(:blocks t)
        want (vec (distinct (remove (fn [k] (contains? held k)) ks)))]
    (when (seq want)
      (let [got (r/run (:platform t) (blobs/fetch-blocks (:cfg t) want))]
        (swap! (:blocks t) merge got)
        (note! t :faulted want)
        (swap! (:stats t) (fn [s] (-> s (update :batches inc) (update :gets + (count want)))))))
    (count want)))

(defn block
  "the image under key k: held, or fetched in one batch with the siblings — (sibs) answers the other keys k's parent
   block names (the snapshot's tree roots for a root) — that the tier lacks, k first, at most :siblings keys"
  [t k sibs]
  (note! t :read [k])
  (or (get @(:blocks t) k)
      (let [held @(:blocks t)
            more (remove (fn [s] (or (= s k) (contains? held s))) (when sibs (sibs)))]
        (fetch! t (into [k] (take (dec (:siblings t)) more)))
        (or (get @(:blocks t) k)
            (throw (ex-info (str "eve.net.lazy: block " (subs k 0 16) "… not fetched") {:key k}))))))

(defn- children-of "the sibling thunk of the blocks image img names" [img] (fn [] (codec/child-keys img)))

;; ── values ───────────────────────────────────────────────────────────────────────────────────────────────────────

(defn- state [t k kind sibs] {:tier t :key k :kind kind :sibs sibs})

(defn coll
  "the lazy collection over the block tree under root key k, of kind :map, :set or :vec (a list is read whole:
   realize-tree); sibs the root's siblings thunk (nil: none). No block is fetched"
  [t k kind sibs]
  (if (= kind :list)
    (codec/decode k false (fn [x] (block t x sibs)))
    ((get (:shells t) kind) (state t k kind sibs))))

(defn- band-value
  "the value band bd names, through tier t: a scalar inline; a value block's string, keyword, symbol or char; a
   collection root's lazy collection. sibs: the siblings thunk of the block bd's parent"
  [t bd sibs]
  (let [[kind x] (codec/band-read bd)]
    (case kind
      :scalar x
      :block (let [img (block t x sibs)]
               (if-let [[_ v] (codec/image-text img)]
                 v
                 (let [kd (:t (codec/root-read x img))]
                   (if (= kd :list)
                     (codec/decode x false (fn [y] (block t y (children-of img))))
                     (coll t x kd sibs)))))
      nil)))

(defn- root [st] (codec/root-read (:key st) (block (:tier st) (:key st) (:sibs st))))

(defn realize-tree!
  "fetches every block of the tree under key k the tier lacks, breadth first: one batch a level"
  [t k]
  (loop [front [k]]
    (when (seq front)
      (note! t :read front)
      (fetch! t front)
      (recur (vec (distinct (mapcat (fn [x] (codec/child-keys (get @(:blocks t) x))) front)))))))

(defn realize
  "x as a plain value: a lazy collection read whole (realize-tree!, then eve.net.codec/decode), a plain collection
   with every lazy collection in it realized; anything else itself"
  [x]
  (let [deep? (fn [xs] (some (fn [y] (or (lazy? y) (coll? y))) xs))]
    (cond
      (lazy? x) (let [{:keys [tier key kind]} (-tree x)]
                  (realize-tree! tier key)
                  (codec/decode key (= :set kind) (fn [k] (get @(:blocks tier) k))))
      (map? x) (if (deep? (concat (keys x) (vals x)))
                 (into (empty x) (map (fn [[k v]] [(realize k) (realize v)])) x)
                 x)
      (vector? x) (if (deep? x) (mapv realize x) x)
      (set? x) (if (deep? x) (into (empty x) (map realize) x) x)
      (seq? x) (if (deep? x) (apply list (map realize x)) x)
      :else x)))

;; ── maps and sets: a key's path through the hamt ─────────────────────────────────────────────────────────────────

(def ^:private NONE ::none)

(defn- entry-band
  "the band of key k's entry in the hamt under st's root, or NONE; [the band, the siblings thunk of its node]"
  [st k]
  (let [t (:tier st)
        rt (root st)
        rimg (get @(:blocks t) (:key st))]
    (if-let [[kb h] (codec/hamt-key k)]
      (loop [nk (:child rt) sibs (children-of rimg) shift 0]
        (if (nil? nk)
          NONE
          (let [img (block t nk sibs)
                [what x] (codec/node-step img kb h shift)]
            (case what
              :child (recur x (children-of img) (+ shift 5))
              :entry [x (children-of img)]
              NONE))))
      NONE)))

(defn m-count "a lazy map's or set's count (its root block)" [st] (:n (root st)))

(defn m-get
  "the value of key k in a lazy map (a set: the element equal to k), else nf: the blocks on k's path, fetched as
   missed"
  [st k nf]
  (let [e (entry-band st k)]
    (if (= e NONE) nf (band-value (:tier st) (first e) (second e)))))

(defn m-contains? "does the lazy map hold key k (the set element k)" [st k] (not= NONE (entry-band st k)))

(defn- node-seq [t nk sibs set?]
  (lazy-seq
   (let [img (block t nk sibs)
         {:keys [entries children]} (codec/node-read img)
         s (children-of img)]
     (concat (map (fn [[kb bd]] (if set? (band-value t bd s) (first {(codec/key-value kb) (band-value t bd s)}))) entries)
             (mapcat (fn [c] (node-seq t c s set?)) children)))))

(defn m-seq
  "a lazy map's entries (a set's elements) as a lazy seq, each node fetched as the seq reaches it; nil when empty"
  [st]
  (let [t (:tier st)
        rt (root st)]
    (when (:child rt)
      (seq (node-seq t (:child rt) (children-of (get @(:blocks t) (:key st))) (= :set (:kind st)))))))

;; ── vectors: an index's path through the trie, and the chunks ahead ──────────────────────────────────────────────

(defn- leaf-of
  "[the leaf (or tail) image holding element i, i's place in it] — the trie's nodes fetched as missed"
  [st rt i]
  (let [t (:tier st)
        rimg (get @(:blocks t) (:key st))
        tailoff (- (:n rt) (:tail-n rt))]
    (if (>= i tailoff)
      [(block t (:tail rt) (children-of rimg)) (- i tailoff)]
      (loop [nk (:trie rt) sibs (children-of rimg) shift (:shift rt)]
        (let [img (block t nk sibs)]
          (if (zero? shift)
            [img (codec/digit i 0)]
            (recur (codec/band-read-key (nth (codec/vec-node-bands img) (codec/digit i shift))) (children-of img) (- shift 5))))))))

(defn- rings!
  "fetches the trees under the keys ks, breadth first — one batch a ring — to at most :ahead-depth rings and
   :ahead-blocks blocks"
  [t ks]
  (loop [front (vec (distinct ks)) depth 0 budget (:ahead-blocks t)]
    (when (and (seq front) (< depth (:ahead-depth t)) (pos? budget))
      (let [front (vec (take budget front))]
        (fetch! t front)
        (recur (vec (distinct (mapcat (fn [k] (codec/child-keys (get @(:blocks t) k))) front)))
               (inc depth)
               (- budget (count front)))))))

(defn- ahead!
  "chunks c .. c+:ahead of the lazy vector in hand: every chunk not yet rung has its leaf found (the trie's blocks as
   missed) and its elements' trees fetched, the chunks together, a ring a batch"
  [st rt c]
  (let [t (:tier st)
        n (:n rt)
        cs (filter (fn [x] (and (< (* 32 x) n) (not (contains? @(:rung t) [(:key st) x]))))
                   (range c (+ c 1 (:ahead t))))]
    (when (seq cs)
      (let [ks (mapcat (fn [x] (codec/child-keys (first (leaf-of st rt (* 32 x))))) cs)]
        (rings! t ks)
        (swap! (:rung t) into (map (fn [x] [(:key st) x]) cs))))))

(defn v-count "a lazy vector's count (its root block)" [st] (:n (root st)))

(defn v-nth
  "element i of a lazy vector, else nf: the trie's blocks on i's path and the element's block, fetched as missed; with
   :ahead > 0, i's chunk and the next :ahead chunks fetched first (U9)"
  [st i nf]
  (let [rt (root st)]
    (if (and (integer? i) (<= 0 i) (< i (:n rt)))
      (do (when (pos? (:ahead (:tier st))) (ahead! st rt (quot i 32)))
          (let [[leaf j] (leaf-of st rt i)]
            (band-value (:tier st) (nth (codec/vec-node-bands leaf) j) (children-of leaf))))
      nf)))

(defn v-seq "a lazy vector's elements as a lazy seq (nth across the indices: the lookahead's); nil when empty" [st]
  (let [n (v-count st)] (when (pos? n) (map (fn [i] (v-nth st i nil)) (range n)))))

(defn equiv
  "does the lazy collection with state st equal o (both read whole)"
  [st o]
  (let [x (realize ((get (:shells (:tier st)) (:kind st)) st))]
    (= x (realize o))))

;; ── eve's shells (host-deftype: the JVM's interfaces as written, ClojureScript's protocols, …) ──────────────────

(defn- whole [st] (realize ((get (:shells (:tier st)) (:kind st)) st)))

(eve/host-deftype LazyMap [st mta]
  ILazyTree
  (-tree [_] st)
  clojure.lang.Counted
  (count [_] (m-count st))
  clojure.lang.Seqable
  (seq [_] (m-seq st))
  clojure.lang.IMeta
  (meta [_] mta)
  clojure.lang.IObj
  (withMeta [_ m] (LazyMap. st m))
  clojure.lang.ILookup
  (valAt [_ k] (m-get st k nil))
  (valAt [_ k nf] (m-get st k nf))
  clojure.lang.Associative
  (containsKey [_ k] (m-contains? st k))
  (entryAt [_ k] (when (m-contains? st k) (first {k (m-get st k nil)})))
  (assoc [_ k v] (assoc (whole st) k v))
  clojure.lang.IPersistentMap
  (without [_ k] (dissoc (whole st) k))
  (assocEx [_ k v] (if (m-contains? st k) (throw (ex-info "Key already present" {:key k})) (assoc (whole st) k v)))
  clojure.lang.IPersistentCollection
  (cons [_ o] (conj (whole st) o))
  (empty [_] {})
  (equiv [_ o] (equiv st o))
  clojure.lang.IHashEq
  (hasheq [_] (hash (whole st)))
  clojure.lang.IFn
  (invoke [_ k] (m-get st k nil))
  (invoke [_ k nf] (m-get st k nf))
  clojure.lang.MapEquivalence
  java.lang.Iterable
  (iterator [_] (clojure.lang.SeqIterator. (m-seq st)))
  java.util.Map
  (size [_] (m-count st))
  (isEmpty [_] (zero? (m-count st)))
  (get [_ k] (m-get st k nil))
  java.lang.Object
  (toString [_] (pr-str (whole st)))
  (equals [_ o] (equiv st o))
  (hashCode [_] (hash (whole st))))

(eve/host-deftype LazySet [st mta]
  ILazyTree
  (-tree [_] st)
  clojure.lang.Counted
  (count [_] (m-count st))
  clojure.lang.Seqable
  (seq [_] (m-seq st))
  clojure.lang.IMeta
  (meta [_] mta)
  clojure.lang.IObj
  (withMeta [_ m] (LazySet. st m))
  clojure.lang.ILookup
  (valAt [_ k] (m-get st k nil))
  (valAt [_ k nf] (m-get st k nf))
  clojure.lang.IPersistentSet
  (disjoin [_ k] (disj (whole st) k))
  (contains [_ k] (m-contains? st k))
  (get [_ k] (m-get st k nil))
  clojure.lang.IPersistentCollection
  (cons [_ o] (conj (whole st) o))
  (empty [_] #{})
  (equiv [_ o] (equiv st o))
  clojure.lang.IHashEq
  (hasheq [_] (hash (whole st)))
  clojure.lang.IFn
  (invoke [_ k] (m-get st k nil))
  (invoke [_ k nf] (m-get st k nf))
  java.lang.Iterable
  (iterator [_] (clojure.lang.SeqIterator. (m-seq st)))
  java.util.Set
  (size [_] (m-count st))
  (isEmpty [_] (zero? (m-count st)))
  java.lang.Object
  (toString [_] (pr-str (whole st)))
  (equals [_ o] (equiv st o))
  (hashCode [_] (hash (whole st))))

(eve/host-deftype LazyVec [st mta]
  ILazyTree
  (-tree [_] st)
  clojure.lang.Sequential
  clojure.lang.Counted
  (count [_] (v-count st))
  clojure.lang.Seqable
  (seq [_] (v-seq st))
  clojure.lang.IMeta
  (meta [_] mta)
  clojure.lang.IObj
  (withMeta [_ m] (LazyVec. st m))
  clojure.lang.ILookup
  (valAt [_ k] (v-nth st k nil))
  (valAt [_ k nf] (v-nth st k nf))
  clojure.lang.Indexed
  (nth [_ i] (let [x (v-nth st i NONE)] (if (= x NONE) (throw (ex-info (str "Index " i " out of bounds") {:index i})) x)))
  (nth [_ i nf] (v-nth st i nf))
  clojure.lang.Associative
  (containsKey [_ k] (and (integer? k) (<= 0 k) (< k (v-count st))))
  (entryAt [_ k] (when (and (integer? k) (<= 0 k) (< k (v-count st))) (first {k (v-nth st k nil)})))
  (assoc [_ k v] (assoc (whole st) k v))
  clojure.lang.IPersistentVector
  (length [_] (v-count st))
  (assocN [_ i v] (assoc (whole st) i v))
  clojure.lang.IPersistentStack
  (peek [_] (let [n (v-count st)] (when (pos? n) (v-nth st (dec n) nil))))
  (pop [_] (pop (whole st)))
  clojure.lang.IPersistentCollection
  (cons [_ o] (conj (whole st) o))
  (empty [_] [])
  (equiv [_ o] (equiv st o))
  clojure.lang.IHashEq
  (hasheq [_] (hash (whole st)))
  clojure.lang.IFn
  (invoke [_ i] (v-nth st i nil))
  java.lang.Iterable
  (iterator [_] (clojure.lang.SeqIterator. (v-seq st)))
  java.util.List
  (size [_] (v-count st))
  (isEmpty [_] (zero? (v-count st)))
  (get [_ i] (v-nth st i nil))
  java.lang.Object
  (toString [_] (pr-str (whole st)))
  (equals [_ o] (equiv st o))
  (hashCode [_] (hash (whole st))))

(defn default-shells "eve's own lazy types, by kind" []
  {:map (fn [st] (LazyMap. st nil)) :set (fn [st] (LazySet. st nil)) :vec (fn [st] (LazyVec. st nil))})
