(ns eve.crypto-io
  "THE CRYPTO FEATURE'S BYTE EDGE: eve.crypto takes and returns eve.bin binaries (doc/flat/BIN.md) on every host — no
   vector of 0..255 in or out (the U2 unit, 2026-12-09: on ValueScript one fetched block crossed vector <-> binary
   about five times, eve.crypto's own round trip among them). Every host's eve.crypto adapter (adapters/crypto/*)
   reads its arguments and builds its answers here:

     (run x where)     [host-bytes off n]: the bytes of binary x WHERE THEY LIE — a chunk view's own host byte array
                       (the JVM's byte[], JavaScript's Uint8Array), no copy; a view of a domain's block is copied once
                       (eve.bin's run). A native adapter hands (host-bytes, off, n) to its platform's digest or cipher.
     (whole x where)   a host byte array of exactly x's bytes: the array x views when x is all of it, a subarray view
                       on JavaScript, else one copy — for a platform call that takes a whole array
     (ints x where)    x's bytes as a vector of 0..255 — the portable code's input (eve.net.portable-crypto and the
                       big-integer and edwards25519 rows, which compute over vectors)
     (view hb)         the binary of host byte array hb, a view, no copy (hb is fresh: the platform's answer)
     (of-ints v)       the binary of a vector of 0..255 (the portable code's answer), one copy
     (out x)           an answer as a binary: nil as nil, a binary as itself, a host byte array viewed, a vector copied

   A host byte array handed in is read in place too (eve.bin's edge in: a host array is bytes, not a vector). Anything
   else — above all a vector of 0..255 — is refused with ex-info {:type :not-binary}: a byte vector reaching eve.crypto
   is a defect to fix where the vector was made (eve.net.bytes/of-ints for a literal), never a value to convert here.

   This namespace loads BELOW eve.bin (eve.bin's macros load eve.flat.chunk, which reads eve.crypto), so it reaches
   the binary through eve.deftype-proto.serialize's binary slot, which eve.bin fills at its load. An answer is built
   through that slot too: a program that makes a binary has loaded eve.bin; one that only asks for random bytes
   requires eve.bin itself (the slot throws {:type :eve/no-bin} before it loads)."
  (:refer-clojure :exclude [aget aset alength unchecked-byte transient persistent! conj! ints])
  (:require [eve.host :refer [aget aset alength unchecked-byte transient persistent! conj!]]
            [eve.encoding :as enc]
            [eve.deftype-proto.serialize :as ser]))

(def ^:private host-bytes-type
  ;; the host's byte array type, from eve.encoding's own constructor (as eve.bin names it)
  (type (enc/make-bytes 0)))

(defn host-bytes?
  "x is a host byte array (eve.encoding's make-bytes type; on JavaScript any Uint8Array, a Node Buffer among them)."
  [x]
  #?(:cljs (instance? js/Uint8Array x)
     :default (and (some? x) (identical? host-bytes-type (type x)))))

(defn binary? "x is an eve.bin binary" [x] (ser/bin? x))

(defn refuse
  "The thrown ex-info {:type :not-binary} for argument x of eve.crypto/<where>."
  [x where]
  (throw (ex-info (str "eve.crypto/" where ": not an eve.bin binary (" (pr-str (type x)) ") — a byte vector is made a "
                       "binary where it is made (eve.net.bytes/of-ints for a literal), never converted here")
                  {:type :not-binary :where where :got (type x)})))

(defn run
  "[host-bytes off n] of binary (or host byte array) x — its bytes where they lie; else the :not-binary refusal."
  [x where]
  (cond (ser/bin? x) (let [r (ser/bin-run x)] [(nth r 0) (nth r 1) (ser/bin-length x)])
        (host-bytes? x) [x 0 (alength #?(:clj ^bytes x :default x))]
        :else (refuse x where)))

(defn whole
  "A host byte array of exactly x's bytes: the array x views when x covers all of it; on JavaScript a subarray (a
   view); else one copy."
  [x where]
  (let [r (run x where) #?(:clj ^bytes hb :default hb) (nth r 0) off (nth r 1) n (nth r 2)]
    (if (and (zero? off) (== n (alength hb)))
      hb
      #?(:cljs (.subarray hb off (+ off n))
         :default (let [out (enc/make-bytes n)] (enc/arraycopy hb off out 0 n) out)))))

(defn run-ints
  "The n bytes of host byte array hb from off, as a vector of 0..255."
  [#?(:clj ^bytes hb :default hb) off n]
  (loop [i 0 v (transient [])]
    (if (< i n)
      (recur (inc i) (conj! v (bit-and (aget hb (+ off i)) 0xFF)))
      (persistent! v))))

(defn ints
  "x's bytes as a vector of 0..255 (the portable code's input)."
  [x where]
  (let [r (run x where)] (run-ints (nth r 0) (nth r 1) (nth r 2))))

(defn view
  "The binary of host byte array hb — a view, no copy (hb is the platform's fresh answer, held by nobody else). On
   JavaScript a Node Buffer or a subarray is first re-viewed as a plain Uint8Array over the same memory (eve.bin reads
   a run in place only from its host type)."
  [#?(:clj ^bytes hb :default hb)]
  #?(:cljs (let [u (if (identical? (type hb) js/Uint8Array) hb (js/Uint8Array. (.-buffer hb) (.-byteOffset hb) (.-length hb)))]
             (ser/bin-view u 0 (.-length u)))
     :default (ser/bin-view hb 0 (alength hb))))

(defn of-ints
  "The binary of the bytes xs (each 0..255): one copy into a fresh host byte array."
  [xs]
  (let [xs (vec xs) n (count xs) out (enc/make-bytes n)]
    (loop [i 0] (when (< i n) (aset out i (unchecked-byte (nth xs i))) (recur (inc i))))
    (ser/bin-view out 0 n)))

(defn out
  "An adapter's answer as a binary: nil as nil (a tag that does not verify, no point, no inverse), a binary as itself,
   a host byte array viewed, a sequence of 0..255 copied once."
  [x]
  (cond (nil? x) nil
        (ser/bin? x) x
        (host-bytes? x) (view x)
        :else (of-ints x)))
