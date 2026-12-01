(ns eve.flat.source
  "The field source a generated flat sister reads through (FORMAT-V1 §6,
   lane H5): one record node, or one row of a batch, of a packed chunk.
   eve.flat.chunk provides the two sources; the sister classes
   eve-deftype generates call this protocol from their method bodies, the
   same place the persistent kind calls eve.slab-io on its block.

   A leaf namespace on purpose: the chunk, the sister generator
   (eve.deftype-proto.sio) and eve.flat.sister all depend on it, and it
   depends on nothing.")

(defprotocol IFieldSource
  "What a sister reads its fields from, in place of a slab block."
  (-field [src kw]
    "The value of field kw: a scalar, a plain value, a flat handle, or a
     nested type's sister — the shape the persistent kind's field read of
     the same field answers.")
  (-field-map [src]
    "An array-map of every field keyword to its value, declaration order.")
  (-source-bytes [src]
    "The chunk bytes this source reads."))

(defprotocol ISister
  "A generated flat sister: the packed kind of an eve-deftype."
  (-sister-source [v] "The IFieldSource this sister reads through.")
  (-sister-type-key [v] "The \"ns/Type\" key of the type this is a sister of."))

(defprotocol IView
  "A generated view: the in-flight kind of an eve-deftype, what a value of
   the type is between a swap! and an IO edge (John, 2026-12-01). It owns
   no Eve memory and is never stored: it reads its fields through a field
   source — the values it was constructed from outside a swap!, or bytes
   that already exist."
  (-view-source [v] "The IFieldSource this view reads through.")
  (-view-type-key [v] "The \"ns/Type\" key of the type this is a view of.")
  (-own [v]
    "The type's persistent instance of this view's fields, built in the
     Eve domain bound at the call (inside a swap!)."))

(defn view-kind?
  "x is a generated view (IView). On the JVM one instanceof of the interface
   every inline implementation carries — eve.flat.chunk's sister test, for
   the same reason: a satisfies? MISS walks the class's supers there, and
   this test runs for every value a pack converts, on every store and on
   every equality against another kind."
  [x]
  #?(:jank (satisfies? IView x) :bb (satisfies? IView x) :glj (satisfies? IView x)
     :clj (instance? eve.flat.source.IView x)
     :default (satisfies? IView x)))

(defn sister-kind?
  "x is a generated flat sister (ISister); the same test, the same way."
  [x]
  #?(:jank (satisfies? ISister x) :bb (satisfies? ISister x) :glj (satisfies? ISister x)
     :clj (instance? eve.flat.source.ISister x)
     :default (satisfies? ISister x)))

(defn twin-field-map
  "other's fields when it is a view or a flat sister of type-key, else nil.
   Outside a swap! a value of a type is its view, and at an IO edge its flat
   kind: the same value in two kinds, equal field for field (a value read
   back from the edge equals the one that was written)."
  [type-key other]
  (cond (view-kind? other)
        (when (= type-key (-view-type-key other)) (-field-map (-view-source other)))
        (sister-kind? other)
        (when (= type-key (-sister-type-key other)) (-field-map (-sister-source other)))
        :else nil))

(defn field-source
  "The field source x reads through when it is one of a type's two
   value-only kinds — its view (between an atom and an IO edge) or its flat
   sister (at the edge) — else nil. Code that asked a delivered value for
   -sister-source asks this, and works for both kinds."
  [x]
  (cond (view-kind? x) (-view-source x)
        (sister-kind? x) (-sister-source x)
        :else nil))

(defn type-key-of
  "The \"ns/Type\" key of the type x is a view or a flat sister of, else nil."
  [x]
  (cond (view-kind? x) (-view-type-key x)
        (sister-kind? x) (-sister-type-key x)
        :else nil))

(defn own-field
  "A field value on its way into the persistent kind: a view is owned
   (its persistent kind, built in the bound domain); anything else as is."
  [x]
  (if (view-kind? x) (-own x) x))

(deftype ValuesSource [kws vals]
  IFieldSource
  ;; a type has a handful of fields: the keyword's place by a scan of the
  ;; type's own keyword vector (shared by every value of the type), the
  ;; value at that place — no map is built to construct or to read
  (-field [_ kw]
    (let [n (count kws)]
      (loop [i 0]
        (if (< i n)
          (if (= (nth kws i) kw) (nth vals i) (recur (inc i)))
          nil))))
  (-field-map [_] (apply array-map (interleave kws vals)))
  (-source-bytes [_] nil))

(defn values-source
  "A field source over field values: kws the type's field keywords in
   declaration order (one vector a type), vals the values in that order.
   No bytes, nothing packed, no map built."
  [kws vals]
  (ValuesSource. kws vals))
