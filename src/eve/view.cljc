(ns eve.view
  "Views: what a read of an eve atom answers outside `$` (the value model's
   V9, docs/ds-in-eve/EVE-FIX-PLAN.md §0 and X10). A view is a window onto
   the version the read pinned — no copy. Lookups (get, keyword invoke,
   get-in, nth, find, contains?, count, a deftype's field reads and protocol
   methods) read that version in place: a scalar answers itself, a subtree
   answers a child view of the same read. Consuming operations (seq and all
   built on it, =, hash, print, assoc/conj/dissoc, storing into an atom) pack
   that subtree once into flat data and act on the flat copy.

   The read's pin is held by its cell, which every view of the read
   references; it is released when the host GC collects the read's last view
   (JVM java.lang.ref.Cleaner, jolt weak references, JS
   FinalizationRegistry) — read-end B. Read-end C holds no pin: each access
   pins briefly and the read ends at the domain's next commit; a host with no
   GC hook reads in C. Inside `$` reads stay the region's (pinned until `$` exits).

   An eve-deftype's view is its generated flat sister over a field source
   that reads the pinned block: it answers the type's protocols, and the
   fields its methods read come back as views of the same read."
  (:refer-clojure :exclude [volatile! long double bytes shorts ints longs floats doubles objects booleans])
  (:require [eve.host :refer [volatile! long double bytes shorts ints longs floats doubles objects booleans]]
            [eve.deftype-proto.data :as d]
            [eve.atom :as ea]
            [eve.flat.chunk :as chunk]
            [eve.fast-proto :as fp]
            [eve.flat.source :as source]
            [eve.encoding :as enc]
            [eve.flat.sister :as sister]
            [eve.flat.freeze :as freeze]
            [eve.read-region :as rr]
            [eve.deftype-proto.macros :as eve]
            ;; a reader-registering type is defined below: the registry must load first (a ClojureScript
            ;; bundle orders by requires; eve.deftype-guard-test's reader-registration-load-order)
            [eve.type-readers]
            [eve.record-context :as record-context]
            [eve.vec :as ev]
            [eve.set :as es]
            [eve.core :as e]
            [eve.gc :as gc]
            [eve.bin :as bin]))

;; ---------------------------------------------------------------------------
;; the read's cell: holds the pin's release; collected with the last view
;; ---------------------------------------------------------------------------

;; gc: the GC hook's token (eve.gc/token), held by the cell alone, so the read
;; ends when the cell is collected
(deftype Cell [release open? acc gc domain])

;; The host's GC hook (feature gc: eve.gc, one adapter per host capability,
;; adapters/gc): what ends a read whose last view the program dropped (read
;; hygiene: a pin left open blocks every process sharing the domain from
;; reclaiming). With none, reads are C (no pin of their own) — no pin is ever
;; left open.

(defn sweep!
  "Release every read whose cell the GC has collected (where the host's hook
   is swept by eve; a no-op elsewhere). eve calls it at every read."
  []
  (gc/sweep!))

(defn available?
  "True on a host whose GC can end a read (read-end B is possible there;
   views are built on every host — C needs no GC)."
  []
  (gc/available?))

(defn- env-setting
  "A setting from the environment (NAME) or a JVM system property (prop),
   else nil."
  [name prop]
  #?(:clj (or (System/getenv name) (System/getProperty prop))
     :cljs (when (and (exists? js/process) (.-env js/process))
             (aget (.-env js/process) name))
     :default nil))

(defonce ^:private read-end
  ;; where a read outside `$` ends (EVE_READ_END / eve.read-end):
  ;;   :gc      (B) when the host GC collects its last view
  ;;   :commit  (C) at the next commit in its domain (any atom, any
  ;;            process): it holds no pin; used after that, it throws
  ;; B needs the host's GC hook; a host with none reads in C, which needs
  ;; no GC (each access pins briefly and checks the domain epoch)
  (atom (if (or (not (gc/available?)) (= "commit" (env-setting "EVE_READ_END" "eve.read-end"))) :commit :gc)))

(defn set-read-end!
  "Where a read outside `$` ends: :gc (B) or :commit (C). B needs the host's
   GC hook; on a host with none the read stays in C."
  [mode]
  (reset! read-end (if (and (= :gc mode) (not (gc/available?))) :commit mode)))

(defn read-end-mode [] @read-end)

(defn- release-once
  "The read's release, run once. Built in its own scope: what the GC hook
   keeps (the release) must not reach the cell, and an interpreter's closure
   (glojure's) holds its whole enclosing scope, not only what it names."
  [open? release]
  (fn [] (when @open? (vreset! open? false) (release))))

(defn- cell-for
  "The cell of a read (ctx: the atom's read api — :epoch, :hold, :enter,
   :exit). Inside `$`: a pin of its own, released at the region's exit (V10).
   Outside, read-end :gc (B): a pin of its own, released when the host GC
   collects the cell (V9). Outside, read-end :commit (C): no pin — each
   access pins briefly and the read ends at the domain's next commit.
   Answers [cell, release-now] (release-now: let the read go at once, for a
   read that answered no view)."
  [ctx]
  (let [open? (volatile! true)]
    (if (and (= :commit @read-end) (not (rr/active?)))
      [(Cell. (fn []) open? (select-keys ctx [:enter :exit :epoch]) nil (:domain ctx)) (fn [])]
      (let [once (release-once open? ((:hold ctx)))
            region? (rr/active?)
            ;; the GC hook's token, held by the cell alone: collected with it
            c (Cell. once open? nil (when-not region? (gc/token once)) (:domain ctx))]
        (when region? (rr/on-exit! once))
        [c once]))))

(defn- ended! [^Cell cell]
  (vreset! (.-open? cell) false)
  (throw (ex-info "eve view: used after its read ended (its $ exited, or — read-end :commit — its domain committed since)"
                  {:type :eve/read-ended})))

;; babashka: a read under a view decodes a nested collection with
;; record-context/*slab-values* bound, so its reader-of (adapters/types/bb)
;; answers eve's type — which wrap answers as a child view — not the host's own
;; collection. Unbound, a nested vector read through a view was a host
;; PersistentVector holding the source domain's raw eve maps: not views, not
;; flat, and refused by a store into any other atom (MEASURED 2026-12-01 on main
;; 6f52953 and d9e7d25: "An Eve value allocated in a different slab domain cannot
;; be put in this one"). Every other host's reads answer eve's type unbound
;; (Glojure's answer its own collections by design and are left so).
(defn- slab-read [^Cell cell f]
  #?(:bb (binding [record-context/*slab-values* true] (f))
     ;; ClojureScript: every in-process domain is the one module slab, so an atom reference a read decodes is told its
     ;; domain by the read (eve.atom/*reading-domain*, FORMAT-DECISIONS §13); elsewhere a domain's slab names it
     :cljs (if-let [ds (.-domain cell)] (binding [ea/*reading-domain* ds] (f)) (f))
     :default (f)))

;; a reducing fn handed elements from inside a read runs with the caller's
;; *slab-values*, not the read's: on babashka a swap! inside it reads as any
;; other swap! does
(defn- caller-rf [f]
  #?(:bb (let [outer record-context/*slab-values*]
           (fn ([acc x] (binding [record-context/*slab-values* outer] (f acc x)))
             ([acc k v] (binding [record-context/*slab-values* outer] (f acc k v)))))
     :default f))

(defn- in
  "(f), which reads the persistent value under cell, while the read is open:
   refused once it ended. read-end :commit (C): the read holds no pin of its
   own — each access pins this thread at the domain's current epoch, checks
   no commit has happened since the read (the domain epoch is unchanged), and
   lets go."
  [^Cell cell f]
  (if-let [acc (.-acc cell)]
    (let [now ((:enter acc))]
      (try
        (when (or (not @(.-open? cell)) (not= now (:epoch acc)))
          (ended! cell))
        (slab-read cell f)
        (finally ((:exit acc)))))
    (do (when-not @(.-open? cell) (ended! cell))
        (slab-read cell f))))

;; ---------------------------------------------------------------------------
;; consuming: the subtree packed once, flat (under the read's pin)
;; ---------------------------------------------------------------------------

(defprotocol IView
  (-raw [v] "the persistent value this view reads")
  (-flat [v] "this view's subtree as flat data (packed once)")
  (-values? [v] "this view reads the values given (a constructor's, no domain bound), not a pinned version")
  (-shared [v] "the persistent value this view reads when its read holds a pin of its own (a store may hold it by its
                pointer), else nil"))

(defn- consume [raw fl cell]
  (or @fl (vreset! fl (in cell (fn [] (freeze/deliver-flat raw))))))

(declare wrap values-view)

;; The cell of every view over the VALUES GIVEN (a constructor with no domain
;; bound; below): open for good, it pins and releases nothing. A view is such
;; a view exactly when this is its cell — one identical? test.
;; clojerl compiles a def's value into its module as a literal: the release is a named fn (an anonymous one is not a
;; literal: eve.view did not load there, 2026-12-02), and the open flag a clojerl atom, which reads its initial value
;; in every process (a volatile! there is a process-dictionary entry of the process that loaded this namespace).
(defn- no-release [])
(def ^:private values-cell (Cell. no-release #?(:clje (atom true) :default (volatile! true)) nil nil nil))

(defn- values? [cell] (identical? cell values-cell))

(defn- edge-flat
  "The flat form the IO edge asks a view for (its chunk bytes, its digest):
   the consumed subtree where that is packed — a view of a pinned version —
   and, for a view over the values given, those values packed here, at the
   edge."
  [raw fl cell]
  (let [f (consume raw fl cell)]
    (if (values? cell) (freeze/deliver-flat f) f)))

(defn- kept
  "r, what a consuming operation on a view under cell answered. For a view of
   a pinned version, r as it is (the packed copy's answer). For a view over
   the values given, r's own view: outside a transaction a collection stays
   its view (John, 2026-12-01)."
  [cell r]
  (cond
    (not (values? cell)) r
    (map? r) (values-view :map r)
    (vector? r) (values-view :vector r)
    (set? r) (values-view :set r)
    :else r))

;; ---------------------------------------------------------------------------
;; reducing in place: the transducer path, nothing packed
;; ---------------------------------------------------------------------------
;; A reduce (and so transduce, into, run!, every reducible consumer) over a
;; view of a pinned version walks the persistent value where it lies, under the
;; read's pin, and hands the reducing fn each element as a read answers it — a
;; scalar as itself, a subtree as a child view of the same read (wrap). Nothing
;; is packed: the subtree is never copied to flat to be consumed (goose-like
;; between an atom and an IO edge; John, 2026-12-01). Early termination by
;; `reduced` stops the walk.
;;
;; Only where the read holds a pin of its own (read-end B, or inside `$`): there
;; a child view keeps the cell, and so the pin, as long as it is reachable.
;; Under read-end C (no pin of its own; a host with no GC hook) a child view
;; ends at the domain's next commit, while the packed elements a reduce answered
;; before outlive it — so C keeps the packed path, unchanged.

(defn- own-pin? [^Cell cell] (nil? (.-acc cell)))

(defn- reduce-view
  "(reduce f init view) for a collection view over raw under cell."
  [raw fl cell f init]
  (cond
    (values? cell) (reduce f init raw)
    (own-pin? cell) (let [f (caller-rf f)] (in cell (fn [] (reduce (fn [acc x] (f acc (wrap x cell))) init raw))))
    :else (reduce f init (consume raw fl cell))))

(defn- reduce-map-view
  "(reduce f init view) for a map view: each element a map entry of the read's
   answers, the stored entry itself where both its key and value answer as
   they are (scalars), so a map of scalars reduces with no entry built."
  [raw fl cell f init]
  (cond
    (values? cell) (reduce f init raw)
    (own-pin? cell)
    (let [f (caller-rf f)]
     (in cell (fn []
               (reduce (fn [acc e]
                         (let [k (key e) v (val e) k' (wrap k cell) v' (wrap v cell)]
                           (f acc (if (and (identical? k k') (identical? v v')) e (enc/map-entry k' v')))))
                       init raw))))
    :else (reduce f init (consume raw fl cell))))

(defn- kvreduce-view
  "(reduce-kv f init view) for a map view."
  [raw fl cell f init]
  (cond
    (values? cell) (reduce-kv f init raw)
    (own-pin? cell) (let [f (caller-rf f)] (in cell (fn [] (reduce-kv (fn [acc k v] (f acc (wrap k cell) (wrap v cell))) init raw))))
    :else (reduce-kv f init (consume raw fl cell))))

;; reduce with no init (Clojure's: no element (f); one element, itself; else f
;; over the first two and on): the same walk with the first element as the seed.
;; The seed's marker is an object of its own (identical? on a keyword is not one
;; object on ClojureScript).
(def ^:private no-seed (volatile! nil))

(defn- reduce1-view [reduce-fn raw fl cell f]
  (let [r (reduce-fn raw fl cell (fn [acc x] (if (identical? acc no-seed) x (f acc x))) no-seed)]
    (if (identical? r no-seed) (f) r)))

;; ---------------------------------------------------------------------------
;; seq in place: what `first`, `map`, `filter`, `sort-by`, `for`, `doseq`,
;; `keys`, `vals` consume
;; ---------------------------------------------------------------------------
;; The same rule as the reduce above: where the read holds a pin of its own, a
;; seq over a read's collection view walks the pinned version in place and
;; answers each element as a read answers it — a scalar as itself, a subtree a
;; child view of the same read — instead of packing the whole subtree to flat
;; first. Under read-end C it packs, as before (a child view ends at the next
;; commit).

(defn- seq-vec-view
  "(seq view) for a vector view: lazy, chunked by range as Clojure's seqs are,
   each element read in place when its chunk is realized — `first`, `some`,
   `take` read only what they consume."
  [raw fl cell]
  (cond
    (values? cell) (seq raw)
    (own-pin? cell) (let [n (in cell (fn [] (count raw)))]
                      (when (pos? n)
                        (seq (map (fn [i] (wrap (in cell (fn [] (nth raw i))) cell)) (range n)))))
    :else (seq (consume raw fl cell))))

(defn- seq-walked
  "(seq view) for a map or set view: one in-place walk (reduce-fn: the map's or
   the set's reduce above) into a vector of what the read answers for each
   element; the persistent kind's own seq realizes its entries whole, so a lazy
   walk here would buy nothing."
  [reduce-fn raw fl cell]
  (cond
    (values? cell) (seq raw)
    ;; clojerl has no transients: eve.view did not compile there, and eve.alpha, which requires it, did not load
    ;; (MEASURED 2026-12-03 ET: view.cljc:308 "Unable to resolve symbol: persistent!")
    (own-pin? cell) #?(:clje (seq (reduce-fn raw fl cell conj []))
                       :default (seq (persistent! (reduce-fn raw fl cell conj! (transient [])))))
    :else (seq (consume raw fl cell))))

(defn view?
  "x is a view (a window onto a pinned version, outside `$`)."
  [x]
  (fp/fast-satisfies? IView x))

(defn flat
  "x's flat form: a view's subtree packed; anything else as is."
  [x]
  (if (view? x) (-flat x) x))

;; ---------------------------------------------------------------------------
;; a deftype's view: its sister over a field source reading the pinned block
;; ---------------------------------------------------------------------------

;; record-context/*slab-values* is read by one thing: babashka's and Glojure's
;; reader-of (adapters/types/{bb,glojure}), which answers a stored eve collection
;; as eve's type while it is bound true, else as the host's own collection. A
;; field read binds it there and only there: on every other host nothing reads
;; it, and the binding was most of what a field read cost (MEASURED 2026-12-01,
;; JVM: 776 bytes and 453 ns of a first read's ~1,000 bytes).
(defn- slab-field [desc raw kw]
  ;; babashka's binding is the read's own (slab-read, in `in`)
  #?(:glj (binding [record-context/*slab-values* true] (sister/field-value desc raw kw))
     :default (sister/field-value desc raw kw)))

(defn- slab-field-values [desc raw]
  #?(:glj (binding [record-context/*slab-values* true] (sister/field-values desc raw))
     :default (sister/field-values desc raw)))

(deftype SlabSource [raw desc cell fl fc]
  source/IFieldSource
  ;; *slab-values* so serialized fields stay eve collections and wrap can
  ;; answer a view / IFlatHandle (glojure's reader-of otherwise materializes
  ;; a host set, and (field p :extra) failed satisfies? IFlatHandle).
  ;; ONE field, read in place (John, 2026-12-01): a field read no longer
  ;; reads every field of the block into a map to pick one.
  ;; and read ONCE a view: the version is pinned and immutable, so the field's
  ;; value — a child view for a reference field — is kept in fc (MEASURED before,
  ;; JVM: a reference field read built a new child view each time, 1,655-1,748 ns
  ;; and about 3,100 bytes a read). A race fills the same value twice.
  (-field [_ kw]
    ;; contains?, not a sentinel compared by identical?: a keyword sentinel is
    ;; not one object on ClojureScript (MEASURED 2026-12-01, Node: the read
    ;; answered the sentinel itself)
    (let [c @fc]
      (if (contains? c kw)
        (get c kw)
        (let [x (wrap (in cell (fn [] (slab-field desc raw kw))) cell)]
          ;; vreset! over the deref, as this file writes every volatile (a host
          ;; whose volatiles are eve.host's refers volatile! alone here)
          (vreset! fc (assoc @fc kw x))
          x))))
  (-field-map [_]
    (into (array-map) (map (fn [[k x]] [k (wrap x cell)]))
          (in cell (fn [] (slab-field-values desc raw)))))
  (-source-bytes [_] (chunk/bytes-of (consume raw fl cell)))
  IView
  (-raw [_] raw)
  (-flat [_] (consume raw fl cell))
  (-values? [_] false)
  (-shared [_] (when (own-pin? cell) raw)))

(defn- sister-desc
  "x's sister descriptor when it has a flat sister to view it through (an
   eve-deftype's, a record's), else nil. Keyed on the sister, not on
   record?: a host's record? can answer true for eve's own map (glojure)."
  [x]
  (when (satisfies? d/ISabpType x)
    (let [desc (sister/descriptor (d/-sabp-type-key x))]
      (when (:factory desc) desc))))

;; the type's generated VIEW where the host realizes one (John, 2026-12-01:
;; between an atom and an IO edge a value is its view); its flat sister on a
;; host that does not
(defn- deftype-view [raw desc cell]
  ((or (sister/view-factory (:type-key desc)) (:factory desc))
   (SlabSource. raw desc cell (volatile! nil) (volatile! {}))))

;; ---------------------------------------------------------------------------
;; collection views
;; ---------------------------------------------------------------------------

;; One body per type, in the CLJ API, realized on every host by
;; eve/host-deftype (the host's eve.types adapter maps the interface names) —
;; the way eve's own map, vector and set types are written. Lookups read the
;; pinned version in place; everything else consumes the subtree (packed once).

(eve/host-deftype ViewMap [raw cell fl]
  IView
  (-raw [_] raw)
  (-flat [_] (consume raw fl cell))
  (-values? [_] (values? cell))
  (-shared [_] (when (and (not (values? cell)) (own-pin? cell)) raw))
  chunk/IFlatHandle
  (-rep [_] (in cell (fn [] (chunk/to-rep raw))))
  (-chunk-bytes [_] (chunk/bytes-of (edge-flat raw fl cell)))
  chunk/IFlatDigest
  (-digest [_] (chunk/digest-of (edge-flat raw fl cell)))
  clojure.lang.Counted
  (count [_] (in cell (fn [] (count raw))))
  clojure.lang.Seqable
  (seq [_] (seq-walked reduce-map-view raw fl cell))
  clojure.lang.IMeta
  (meta [_] (when (values? cell) (meta raw)))
  clojure.lang.IObj
  (withMeta [_ m] (kept cell (with-meta (consume raw fl cell) m)))
  clojure.lang.ILookup
  (valAt [_ k] (wrap (in cell (fn [] (get raw k))) cell))
  (valAt [_ k nf] (if (in cell (fn [] (contains? raw k))) (wrap (in cell (fn [] (get raw k))) cell) nf))
  clojure.lang.Associative
  (containsKey [_ k] (in cell (fn [] (contains? raw k))))
  (assoc [_ k v] (kept cell (assoc (consume raw fl cell) k v)))
  clojure.lang.IPersistentMap
  (without [_ k] (kept cell (dissoc (consume raw fl cell) k)))
  (entryAt [_ k] (when (in cell (fn [] (contains? raw k)))
                   (clojure.lang.MapEntry/create k (wrap (in cell (fn [] (get raw k))) cell))))
  (assocEx [_ k v] (if (in cell (fn [] (contains? raw k)))
                     (throw (ex-info "Key already present" {:key k}))
                     (kept cell (assoc (consume raw fl cell) k v))))
  clojure.lang.IPersistentCollection
  (cons [_ o] (kept cell (conj (consume raw fl cell) o)))
  (empty [_] (if (values? cell) (kept cell (empty raw)) {}))
  (equiv [_ o] (= (consume raw fl cell) (flat o)))
  clojure.lang.IReduce
  (reduce [_ f] (reduce1-view reduce-map-view raw fl cell f))
  clojure.lang.IReduceInit
  (reduce [_ f init] (reduce-map-view raw fl cell f init))
  clojure.lang.IKVReduce
  (kvreduce [_ f init] (kvreduce-view raw fl cell f init))
  clojure.lang.IHashEq
  (hasheq [_] (hash (consume raw fl cell)))
  clojure.lang.IFn
  (invoke [_ k] (wrap (in cell (fn [] (get raw k))) cell))
  (invoke [_ k nf] (if (in cell (fn [] (contains? raw k))) (wrap (in cell (fn [] (get raw k))) cell) nf))
  clojure.lang.MapEquivalence
  java.lang.Iterable
  (iterator [_] (clojure.lang.SeqIterator. (seq-walked reduce-map-view raw fl cell)))
  java.util.Map
  (size [_] (in cell (fn [] (count raw))))
  (isEmpty [_] (zero? (in cell (fn [] (count raw)))))
  (containsValue [_ v] (boolean (some #(= v %) (vals (consume raw fl cell)))))
  (get [_ k] (wrap (in cell (fn [] (get raw k))) cell))
  (put [_ _ _] (throw (UnsupportedOperationException.)))
  (remove [_ _] (throw (UnsupportedOperationException.)))
  (putAll [_ _] (throw (UnsupportedOperationException.)))
  (clear [_] (throw (UnsupportedOperationException.)))
  (keySet [_] (set (keys (consume raw fl cell))))
  (values [_] (vals (consume raw fl cell)))
  (entrySet [_] (set (seq (consume raw fl cell))))
  java.lang.Object
  (toString [_] (pr-str (consume raw fl cell)))
  (equals [_ o] (= (consume raw fl cell) (flat o)))
  (hashCode [_] (hash (consume raw fl cell)))
  IPrintWithWriter
  (-pr-writer [this w opts] (e/pr-writer (-flat this) w opts)))

(eve/host-deftype ViewVec [raw cell fl]
  IView
  (-raw [_] raw)
  (-flat [_] (consume raw fl cell))
  (-values? [_] (values? cell))
  (-shared [_] (when (and (not (values? cell)) (own-pin? cell)) raw))
  chunk/IFlatHandle
  (-rep [_] (in cell (fn [] (chunk/to-rep raw))))
  (-chunk-bytes [_] (chunk/bytes-of (edge-flat raw fl cell)))
  chunk/IFlatDigest
  (-digest [_] (chunk/digest-of (edge-flat raw fl cell)))
  clojure.lang.Sequential
  clojure.lang.Counted
  (count [_] (in cell (fn [] (count raw))))
  clojure.lang.Seqable
  (seq [_] (seq-vec-view raw fl cell))
  clojure.lang.IMeta
  (meta [_] (when (values? cell) (meta raw)))
  clojure.lang.IObj
  (withMeta [_ m] (kept cell (with-meta (consume raw fl cell) m)))
  clojure.lang.ILookup
  (valAt [_ k] (if (and (integer? k) (<= 0 k) (< k (in cell (fn [] (count raw)))))
                 (wrap (in cell (fn [] (nth raw k))) cell) nil))
  (valAt [_ k nf] (if (and (integer? k) (<= 0 k) (< k (in cell (fn [] (count raw)))))
                    (wrap (in cell (fn [] (nth raw k))) cell) nf))
  clojure.lang.Indexed
  (nth [_ i] (wrap (in cell (fn [] (nth raw i))) cell))
  (nth [_ i nf] (if (and (integer? i) (<= 0 i) (< i (in cell (fn [] (count raw)))))
                  (wrap (in cell (fn [] (nth raw i))) cell) nf))
  clojure.lang.IPersistentCollection
  (cons [_ o] (kept cell (conj (consume raw fl cell) o)))
  (empty [_] (if (values? cell) (kept cell (empty raw)) []))
  (equiv [_ o] (= (consume raw fl cell) (flat o)))
  clojure.lang.IHashEq
  (hasheq [_] (hash (consume raw fl cell)))
  clojure.lang.IPersistentStack
  (peek [_] (peek (consume raw fl cell)))
  (pop [_] (kept cell (pop (consume raw fl cell))))
  clojure.lang.IPersistentVector
  (assocN [_ i v] (kept cell (assoc (consume raw fl cell) i v)))
  (length [_] (in cell (fn [] (count raw))))
  (entryAt [_ i] (when (and (integer? i) (<= 0 i) (< i (in cell (fn [] (count raw)))))
                   (clojure.lang.MapEntry/create i (wrap (in cell (fn [] (nth raw i))) cell))))
  clojure.lang.Reversible
  (rseq [_] (rseq (consume raw fl cell)))
  clojure.lang.Associative
  (assoc [_ k v] (kept cell (assoc (consume raw fl cell) k v)))
  (containsKey [_ k] (and (integer? k) (<= 0 k) (< k (in cell (fn [] (count raw))))))
  clojure.lang.IFn
  (invoke [_ i] (wrap (in cell (fn [] (nth raw i))) cell))
  clojure.lang.IReduceInit
  (reduce [_ f init] (reduce-view raw fl cell f init))
  clojure.lang.IReduce
  (reduce [_ f] (reduce1-view reduce-view raw fl cell f))
  java.lang.Iterable
  (iterator [_] (clojure.lang.SeqIterator. (seq-vec-view raw fl cell)))
  java.lang.Object
  (toString [_] (pr-str (consume raw fl cell)))
  (equals [_ o] (= (consume raw fl cell) (flat o)))
  (hashCode [_] (hash (consume raw fl cell)))
  IPrintWithWriter
  (-pr-writer [this w opts] (e/pr-writer (-flat this) w opts)))

(eve/host-deftype ViewSet [raw cell fl]
  IView
  (-raw [_] raw)
  (-flat [_] (consume raw fl cell))
  (-values? [_] (values? cell))
  (-shared [_] (when (and (not (values? cell)) (own-pin? cell)) raw))
  chunk/IFlatHandle
  (-rep [_] (in cell (fn [] (chunk/to-rep raw))))
  (-chunk-bytes [_] (chunk/bytes-of (edge-flat raw fl cell)))
  chunk/IFlatDigest
  (-digest [_] (chunk/digest-of (edge-flat raw fl cell)))
  clojure.lang.Counted
  (count [_] (in cell (fn [] (count raw))))
  clojure.lang.Seqable
  (seq [_] (seq-walked reduce-view raw fl cell))
  clojure.lang.IMeta
  (meta [_] (when (values? cell) (meta raw)))
  clojure.lang.IObj
  (withMeta [_ m] (kept cell (with-meta (consume raw fl cell) m)))
  clojure.lang.ILookup
  (valAt [_ k] (when (in cell (fn [] (contains? raw k))) (wrap (in cell (fn [] (get raw k))) cell)))
  (valAt [_ k nf] (if (in cell (fn [] (contains? raw k))) (wrap (in cell (fn [] (get raw k))) cell) nf))
  clojure.lang.IPersistentSet
  (disjoin [_ k] (kept cell (disj (consume raw fl cell) k)))
  (contains [_ k] (in cell (fn [] (contains? raw k))))
  (get [_ k] (when (in cell (fn [] (contains? raw k))) (wrap (in cell (fn [] (get raw k))) cell)))
  clojure.lang.IPersistentCollection
  (cons [_ o] (kept cell (conj (consume raw fl cell) o)))
  (empty [_] (if (values? cell) (kept cell (empty raw)) #{}))
  (equiv [_ o] (= (consume raw fl cell) (flat o)))
  clojure.lang.IReduce
  (reduce [_ f] (reduce1-view reduce-view raw fl cell f))
  clojure.lang.IReduceInit
  (reduce [_ f init] (reduce-view raw fl cell f init))
  clojure.lang.IHashEq
  (hasheq [_] (hash (consume raw fl cell)))
  clojure.lang.IFn
  (invoke [_ k] (when (in cell (fn [] (contains? raw k))) (wrap (in cell (fn [] (get raw k))) cell)))
  (invoke [_ k nf] (if (in cell (fn [] (contains? raw k))) (wrap (in cell (fn [] (get raw k))) cell) nf))
  java.lang.Iterable
  (iterator [_] (clojure.lang.SeqIterator. (seq-walked reduce-view raw fl cell)))
  java.util.Set
  (size [_] (in cell (fn [] (count raw))))
  (isEmpty [_] (zero? (in cell (fn [] (count raw)))))
  (containsAll [_ c] (in cell (fn [] (every? (fn [x] (contains? raw x)) c))))
  ;; java.util.Collection's toArray: what clojure.core/sort, to-array and the JVM's collections call (RT.toArray). It
  ;; was never implemented, so (sort @a) of a set threw AbstractMethodError (MEASURED 2026-12-02 on main 6f52953, JVM)
  (^objects toArray [this] (clojure.lang.RT/seqToArray (seq this)))
  (^objects toArray [this ^objects a] (clojure.lang.RT/seqToPassedArray (seq this) a))
  (add [_ _] (throw (UnsupportedOperationException.)))
  (remove [_ _] (throw (UnsupportedOperationException.)))
  (addAll [_ _] (throw (UnsupportedOperationException.)))
  (retainAll [_ _] (throw (UnsupportedOperationException.)))
  (removeAll [_ _] (throw (UnsupportedOperationException.)))
  (clear [_] (throw (UnsupportedOperationException.)))
  java.lang.Object
  (toString [_] (pr-str (consume raw fl cell)))
  (equals [_ o] (= (consume raw fl cell) (flat o)))
  (hashCode [_] (hash (consume raw fl cell)))
  IPrintWithWriter
  (-pr-writer [this w opts] (e/pr-writer (-flat this) w opts)))

;; ---------------------------------------------------------------------------
;; a built-in collection's view over the VALUES GIVEN (John, 2026-12-01)
;; ---------------------------------------------------------------------------
;; A constructor with no domain bound answers the collection's view, as an
;; eve-deftype's does: the view type a read answers, over a host collection of
;; the values given in place of a pinned version. Nothing is pinned (its cell
;; is values-cell) and nothing is packed: the host collection is already what
;; a consuming operation acts on, so fl holds it from the start, and what such
;; an operation answers is a view again (kept). A store writes it as the plain
;; collection it reads; the IO edge packs it (edge-flat).

(defn- values-view [kind coll]
  (case kind
    :map (ViewMap. coll values-cell (volatile! coll))
    :vector (ViewVec. coll values-cell (volatile! coll))
    :set (ViewSet. coll values-cell (volatile! coll))
    coll))

;; On a host whose reads out of an atom answer host collections, not these view
;; types, a constructor answers the values given as the host collection too, so
;; the two agree (MEASURED 2026-12-01 on Glojure: a vector and a set read out of
;; an atom are its own Vector and Set; ViewVec there answered nth with a field
;; entry, and neither contains? nor conj).
(d/register-values-view! #?(:glj (fn [_ coll] coll) :default values-view))

;; what d/values-view? answers for a store: a view of these types, over the values given
(d/register-values-view-pred! (fn [x] (and (view? x) (-values? x))))

;; what a store may hold by its pointer: a collection view's, or a deftype view's
;; over the pinned block (its SlabSource's)
(d/register-shared!
 (fn [x]
   (cond (view? x) (-shared x)
         (source/view-kind? x) (let [s (source/-view-source x)] (when (view? s) (-shared s)))
         :else nil)))

;; ---------------------------------------------------------------------------
;; wrap: a value read under cell's pin, as what a read answers
;; ---------------------------------------------------------------------------

(defn- scalar? [x]
  (or (nil? x) (string? x) (number? x) (keyword? x) (symbol? x) (boolean? x) (char? x)))

(defn- slab? [x]
  (and (satisfies? d/IEveRoot x) (satisfies? d/IEveSio x) (some? (d/-eve-sio x))))

(defn- value-array? [x]
  (and (satisfies? d/ISabpType x) (= "eve/ValueArray" (d/-sabp-type-key x))))

(defn wrap
  "x, read under cell's pin, as a read answers it: a scalar as itself; an
   eve-deftype or record as its sister over the pinned block; an eve map,
   vector, value array or set as a view; any other persistent value (a stored
   flat value, a typed array, a dataset, a list...) delivered flat; anything
   else as is."
  [x cell]
  (cond
    (scalar? x) x
    ;; an atom's handle (FORMAT-DECISIONS §13): a reference into its domain, never a value to view
    (d/atom-ref? x) x
    ;; a binary viewing the pinned block (eve.bin): it holds the read's cell, as a view does — or, on a host whose GC
    ;; cannot end a read (read-end C: no pin outlives the access), it is copied once
    (bin/bin? x) (if (bin/slab-view? x) (if (available?) (bin/pinned x cell) (bin/own x)) x)
    (not (slab? x)) x
    (sister-desc x) (deftype-view x (sister-desc x) cell)
    (map? x) (ViewMap. x cell (volatile! nil))
    ;; eve-vector? / eve-hash-set?: on glojure, clojure.core/vector? and
    ;; set? are false for a deftype (completion forces those predicates
    ;; off so the codec does not treat a type as a host collection). A
    ;; reopened record field was then deliver-flat'd to FlatTagged, and
    ;; eve->clj of that dumped {:cnt :root-off} (2026-11-24 ET).
    (or (vector? x) (value-array? x) (ev/eve-vector? x)) (ViewVec. x cell (volatile! nil))
    (or (set? x) (es/eve-hash-set? x)) (ViewSet. x cell (volatile! nil))
    :else (freeze/deliver-flat x)))

(defn- view-of
  "The read's answer for raw (read under a pin whose release is release):
   a view holding the pin until the GC collects it, or — a scalar, or a
   value delivered flat — the value, the pin released at once."
  [raw ctx]
  (let [[cell release-now] (cell-for ctx)
        v (wrap raw cell)]
    (when-not (or (view? v) (source/sister-kind? v) (source/view-kind? v) (and (bin/bin? v) (some? (bin/pin-of v))))
      (release-now))
    v))

;; eve->clj looks through a view to the persistent value it reads (still
;; pinned: the view is reachable for the call)
(d/register-unwrap! (fn [x] (if (view? x) (-raw x) x)))

;; the atom's reads outside `$` answer views on every host: in B where the
;; host's GC can end them, else in C
(ea/register-view-read! (fn [raw ctx] (sweep!) (view-of raw ctx)))
