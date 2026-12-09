(ns eve.net.bytes
  "eve.net's byte API: a THIN layer over eve.bin (doc/flat/BIN.md) — every blob, block image, body, band, trailer,
   digest and key-bytes value eve.net holds is an eve.bin binary, a VIEW where its bytes lie (a flat-io chunk: the
   JVM's byte[], JavaScript's Uint8Array, ValueScript's B1 binary), and a slice is another view of the same bytes, never
   a copy. No vector of 0..255 is a byte value here (the 2026-10-28 byte-vector layer this namespace was is retired:
   the U2 unit, 2026-12-09 — one fetched block was converted vector <-> binary ~5 times on the VS mirror page).

     (hex b) (unhex s)        lower-case hex <-> binary        (to-b64 b) (from-b64 s)  standard base64 <-> binary
     (utf8 s) (utf8->str b)   a string's UTF-8 bytes <-> it    (u32le x) (read-u32le b i) a u32, little-endian
                                                               (u32be x)               a u32, big-endian
     (join [b …])             one binary, one copy             (slice b from to)       a view, no copy
     (ubyte b i) (bcount b)   a byte 0..255, the length        (bin? x)                is x a binary
     (of-ints [x …])          a binary of literal bytes — constants and tests only, never a blob path
     (generate n f)           a binary of n computed bytes, byte i (f i): one fresh array, no sequence of bytes
     (of-host hb) (host-bytes b)  the edges: a host byte array handed in becomes a binary (no copy: the caller hands
                              it over); a binary handed out to a host call is its host byte array (no copy when the
                              binary views a whole array, else one)

   Addresses and seals stay HEX STRINGS where they are identifiers (route-index keys, request keys); content is binary.

   Base64 and hex are the host's codec slot (defect register #50): a host plugs its native codec into eve.encoding
   (bytes->b64, b64->bytes, bytes->hex, hex->bytes — a function there, or nil), and to-b64 / from-b64 / hex / unhex
   answer through it. A plug speaks the HOST BYTE ARRAY (eve.encoding's make-bytes type): bytes->b64 and bytes->hex
   take one, b64->bytes and hex->bytes answer one. The *-portable implementations here are the default every host gets
   when it plugs nothing, and the reference every plug is held to byte for byte (eve/test/eve/net/bytes_codec_test.cljc).
   A string's characters come from eve.encoding/utf16-units (a character's code is the host's business: (int c) is no
   code on ClojureScript).

   eve.bin loads ABOVE this namespace (eve.crypto's portable Ed25519 reads it, and eve.flat.chunk, which eve.bin's
   macros load, reads eve.crypto), so it reaches the binary through eve.deftype-proto.serialize's binary slot
   (BIN.md §5), which eve.bin fills at its load: a call before eve.bin loads throws {:type :eve/no-bin}."
  (:refer-clojure :exclude [aset alength unchecked-byte transient persistent! conj!])
  (:require [eve.host :refer [aset alength unchecked-byte transient persistent! conj!]]
            [eve.encoding :as e]
            [eve.deftype-proto.serialize :as ser]))

(def ^:private HEX "0123456789abcdef")
(def ^:private B64 "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/")

;; ── the binary ───────────────────────────────────────────────────────────────────────────────────────────────────

(defn bin? "x is an eve.bin binary" [x] (ser/bin? x))

(defn- ub "eve.bin's ubyte (b i) → 0..255, from the slot" [] (:ubyte (ser/bin-ops)))

(defn- need!
  "b, when it is a binary; else a thrown ex-info {:type :not-binary} — a byte vector reaching eve.net is a defect to
   fix where it was made, never a value to convert here"
  [b where]
  (if (ser/bin? b)
    b
    (throw (ex-info (str "eve.net.bytes/" where ": not an eve.bin binary (a " (type b) ")")
                    {:type :not-binary :where where}))))

(defn bcount "the byte length of binary b (its field, through the slot: count is no size on ValueScript)" [b]
  ((:length (ser/bin-ops)) (need! b "bcount")))

(defn ubyte "byte i of binary b, unsigned 0..255" [b i] ((ub) b i))

(defn nonempty? "is x a binary of at least one byte (nil: no)" [x] (and (some? x) (pos? (bcount x))))

(defn of-host
  "the binary of host byte array hb — a view of it, no copy: the caller hands hb over and never writes it again (an
   HTTP answer's body, eve.encoding's output, a fresh array built here)"
  [#?(:clj ^bytes hb :default hb)]
  (ser/bin-view hb 0 (alength hb)))

(defn as-bin
  "x as a binary at an edge: a binary as itself, a host byte array viewed (of-host)"
  [x]
  (if (ser/bin? x) x (of-host x)))

(defn host-bytes
  "the host byte array of binary b's bytes, for a host call (an HTTP body, a native codec): the array b views when b
   is the whole of it (no copy — the callee must not write it), else a fresh one (one copy)"
  [b]
  (need! b "host-bytes")
  (let [r (ser/bin-run b) #?(:clj ^bytes hb :default hb) (nth r 0) off (nth r 1)]
    (if (and (zero? off) (== (bcount b) (alength hb))) hb ((:->bytes (ser/bin-ops)) b))))

(defn- fresh
  "a binary of the first n bytes of host byte array out (built here: nobody else holds it)"
  [out n]
  (ser/bin-view out 0 n))

(defn of-ints
  "a binary of the bytes xs (each 0..255) — for literals, constants and tests only"
  [xs]
  (let [xs (vec xs) n (count xs) out (e/make-bytes n)]
    (loop [i 0] (when (< i n) (aset out i (unchecked-byte (nth xs i))) (recur (inc i))))
    (fresh out n)))

(defn generate
  "a binary of n bytes, byte i (f i) (0..255) — built in one fresh host array (a Bloom, a header computed byte by byte)"
  [n f]
  (let [out (e/make-bytes n)]
    (loop [i 0] (when (< i n) (aset out i (unchecked-byte (f i))) (recur (inc i))))
    (fresh out n)))

(defn zeros "a binary of n zero bytes (a fresh array: the host's allocation, never a reused block)" [n]
  (fresh (e/make-bytes n) n))

(defn all-zero? "is every byte of binary b zero" [b]
  (let [n (bcount b) ub (ub)] (loop [i 0] (cond (>= i n) true (zero? (ub b i)) (recur (inc i)) :else false))))

(defn xor-byte "binary b with every byte XOR x (0..255)" [b x]
  (let [n (bcount b) ub (ub) out (e/make-bytes n)]
    (loop [i 0] (when (< i n) (aset out i (unchecked-byte (bit-xor (ub b i) x))) (recur (inc i))))
    (fresh out n)))

(defn slice "the view of bytes [from, to) of binary b — no copy" [b from to] ((:slice (ser/bin-ops)) (need! b "slice") from to))

(defn join
  "the binaries concatenated: one fresh binary, each part's bytes copied into it once"
  [parts]
  (let [parts (vec parts)
        total (reduce (fn [acc p] (+ acc (bcount (need! p "join")))) 0 parts)
        out (e/make-bytes total)]
    (loop [i 0 pos 0]
      (if (< i (count parts))
        (let [p (nth parts i) n (bcount p)]
          (when (pos? n)
            (let [r (ser/bin-run p)] (e/arraycopy (nth r 0) (nth r 1) out pos n)))
          (recur (inc i) (+ pos n)))
        (fresh out total)))))

(defn u32le "the 4 little-endian bytes of a u32, a binary" [x]
  (let [out (e/make-bytes 4)]
    (aset out 0 (unchecked-byte (mod x 256)))
    (aset out 1 (unchecked-byte (mod (quot x 256) 256)))
    (aset out 2 (unchecked-byte (mod (quot x 65536) 256)))
    (aset out 3 (unchecked-byte (quot (mod x 4294967296) 16777216)))
    (fresh out 4)))

(defn u32be "the 4 big-endian bytes of a u32, a binary" [x]
  (let [out (e/make-bytes 4)]
    (aset out 0 (unchecked-byte (quot (mod x 4294967296) 16777216)))
    (aset out 1 (unchecked-byte (mod (quot x 65536) 256)))
    (aset out 2 (unchecked-byte (mod (quot x 256) 256)))
    (aset out 3 (unchecked-byte (mod x 256)))
    (fresh out 4)))

(defn read-u32le "the u32 at offset i of binary b" [b i]
  (let [ub (ub)] (+ (ub b i) (* 256 (ub b (inc i))) (* 65536 (ub b (+ i 2))) (* 16777216 (ub b (+ i 3))))))

;; ── hex ──────────────────────────────────────────────────────────────────────────────────────────────────────────

;; the two hex digits of each byte, so hex is one lookup a byte (it was two nths, a quot, a mod and a str of two:
;; on basilisp a quarter of a network swap's time, py-spy 2026-10-21)
(def ^:private HEX2 (mapv (fn [x] (str (nth HEX (quot x 16)) (nth HEX (mod x 16)))) (range 256)))

(defn hex-portable "lower-case hex of binary b — the portable reference eve.encoding's bytes->hex plug is held to" [b]
  (let [n (bcount b) ub (ub)]
    (loop [i 0 out (transient [])]
      (if (< i n)
        (recur (inc i) (conj! out (nth HEX2 (ub b i))))
        (apply str (persistent! out))))))

(defn hex "lower-case hex of binary b (the host's eve.encoding plug when it has one, else hex-portable)" [b]
  (if e/bytes->hex (e/bytes->hex (host-bytes b)) (hex-portable b)))

;; character tables keyed by the one-character string (str c): a character is a JVM char, a one-character string on
;; ClojureScript and basilisp — (str c) is the same on all, and no host's string method is called
(def ^:private HEX-VAL (into {} (map-indexed (fn [i c] [(str c) (mod i 16)]) "0123456789abcdef0123456789ABCDEF")))
;; base64's digit value of each UTF-16 unit below 128 (-1: not a digit), read by index
(def ^:private B64-OF-UNIT
  (let [us (e/utf16-units B64)] (reduce (fn [t i] (assoc t (nth us i) i)) (vec (repeat 128 -1)) (range 64))))

(defn hex-value "the value 0..15 of a hex digit (either case), or nil" [c] (get HEX-VAL (str c)))

(defn- hex-digit [c]
  (or (hex-value c) (throw (ex-info (str "not a hex digit: " c) {:char c}))))

(defn unhex-portable "the binary of hex text (even length) — the portable reference eve.encoding's hex->bytes plug is held to" [s]
  (when (odd? (count s)) (throw (ex-info "hex text of odd length" {:len (count s)})))
  (let [m (quot (count s) 2) out (e/make-bytes m)]
    (loop [i 0]
      (when (< i m)
        (aset out i (unchecked-byte (+ (* 16 (hex-digit (nth s (* 2 i)))) (hex-digit (nth s (inc (* 2 i)))))))
        (recur (inc i))))
    (fresh out m)))

(defn unhex "the binary of hex text (even length) (the host's eve.encoding plug when it has one, else unhex-portable)" [s]
  (if e/hex->bytes (of-host (e/hex->bytes s)) (unhex-portable s)))

;; ── UTF-8 ────────────────────────────────────────────────────────────────────────────────────────────────────────

(defn utf8
  "the UTF-8 bytes of a string, a binary — by code point, so a host's string type does not matter (a lone surrogate
   is encoded as its own three bytes, as the portable reference always has)"
  [s]
  (let [us (e/utf16-units s)
        n (count us)
        out (e/make-bytes (* 3 n))                        ;; a unit is at most 3 bytes; a pair (2 units) is 4
        put (fn [p x] (aset out p (unchecked-byte x)) (inc p))]
    (loop [i 0 p 0]
      (if (>= i n)
        (fresh out p)
        (let [c (nth us i)
              ;; a surrogate pair is one code point
              pair? (and (>= c 0xD800) (<= c 0xDBFF) (< (inc i) n))
              cp (if pair? (+ 0x10000 (* (- c 0xD800) 1024) (- (nth us (inc i)) 0xDC00)) c)]
          (recur (if pair? (+ i 2) (inc i))
                 (cond (< cp 0x80) (put p cp)
                       (< cp 0x800) (-> p (put (+ 0xC0 (quot cp 64))) (put (+ 0x80 (mod cp 64))))
                       (< cp 0x10000) (-> p (put (+ 0xE0 (quot cp 4096))) (put (+ 0x80 (mod (quot cp 64) 64)))
                                          (put (+ 0x80 (mod cp 64))))
                       :else (-> p (put (+ 0xF0 (quot cp 262144))) (put (+ 0x80 (mod (quot cp 4096) 64)))
                                 (put (+ 0x80 (mod (quot cp 64) 64))) (put (+ 0x80 (mod cp 64)))))))))))

(defn code-points
  "the Unicode code points of UTF-16 units (a surrogate pair is one code point; a lone surrogate stands as itself)"
  [us]
  (let [us (vec us) n (count us)]
    (loop [i 0 out (transient [])]
      (if (>= i n)
        (persistent! out)
        (let [c (nth us i)
              d (when (< (inc i) n) (nth us (inc i)))]
          (if (and (>= c 0xD800) (<= c 0xDBFF) d (>= d 0xDC00) (<= d 0xDFFF))
            (recur (+ i 2) (conj! out (+ 0x10000 (* (- c 0xD800) 1024) (- d 0xDC00))))
            (recur (inc i) (conj! out c))))))))

(defn units->str "the string of UTF-16 units (eve.encoding/code-points->string: a host's characters differ in width)" [us]
  ;; units with no surrogate in them are their code points already. (Two-argument comparisons: basilisp's three-argument
  ;; <= costs twenty times as much — 686 ms against 35 ms over 8,000 units, measured)
  (e/code-points->string (if (some (fn [u] (and (>= u 0xD800) (<= u 0xDFFF))) us) (code-points us) us)))

(defn decode-cp "[code point, byte count] of the UTF-8 sequence at i of binary b" [b i]
  (let [ub (ub) u (fn [k] (ub b (+ i k)))
        c (u 0)]
    (cond (< c 0x80) [c 1]
          (< c 0xE0) [(+ (* 64 (mod c 32)) (mod (u 1) 64)) 2]
          (< c 0xF0) [(+ (* 4096 (mod c 16)) (* 64 (mod (u 1) 64)) (mod (u 2) 64)) 3]
          :else [(+ (* 262144 (mod c 8)) (* 4096 (mod (u 1) 64)) (* 64 (mod (u 2) 64)) (mod (u 3) 64)) 4])))

(defn utf8->str "the string of UTF-8 binary b" [b]
  (let [n (bcount b)]
    (loop [i 0 out (transient [])]
      (if (>= i n)
        (e/code-points->string (persistent! out))
        (let [[cp k] (decode-cp b i)] (recur (+ i k) (conj! out cp)))))))

;; ── base64 ───────────────────────────────────────────────────────────────────────────────────────────────────────

(defn to-b64-portable "standard base64 (padded) of binary b — the portable reference eve.encoding's bytes->b64 plug is held to" [b]
  (let [n (bcount b) ub (ub)]
    ;; a loop by threes, not (range 0 n 3): clojerl's reduce drops a stepped range shorter than its step
    (loop [i 0 out (transient [])]
      (if (< i n)
        (let [b0 (ub b i)
              b1 (if (< (+ i 1) n) (ub b (+ i 1)) 0)
              b2 (if (< (+ i 2) n) (ub b (+ i 2)) 0)
              x (+ (* b0 65536) (* b1 256) b2)]
          (recur (+ i 3)
                 (-> out
                     (conj! (nth B64 (quot x 262144)))
                     (conj! (nth B64 (mod (quot x 4096) 64)))
                     (conj! (if (< (+ i 1) n) (nth B64 (mod (quot x 64) 64)) \=))
                     (conj! (if (< (+ i 2) n) (nth B64 (mod x 64)) \=)))))
        (apply str (persistent! out))))))

(defn to-b64 "standard base64 (padded) of binary b (the host's eve.encoding plug when it has one, else to-b64-portable)" [b]
  (if e/bytes->b64 (e/bytes->b64 (host-bytes b)) (to-b64-portable b)))

(defn from-b64-portable
  "the binary of base64 text (characters outside the alphabet — padding, line breaks — are skipped) — the portable
   reference eve.encoding's b64->bytes plug is held to"
  [s]
  ;; the text's UTF-16 units read once and by index, four digits gathered into x and their three bytes put into one
  ;; host array sized for the whole text, viewed at the length written (no per-character lazy seq: a chain of lazy drops
  ;; is walked again per step on clojerl, 13 s for 5 KB of text; basilisp's lazy keep ~160 µs a byte — 2026-10-24).
  ;; A short tail decodes as a 4-digit group does with the missing digits zero.
  (let [us (e/utf16-units s) m (count us)
        out (e/make-bytes (* 3 (quot (+ m 3) 4)))
        put (fn [p x] (aset out p (unchecked-byte x)) (inc p))]
    (loop [j 0 x 0 k 0 p 0]
      (if (>= j m)
        (fresh out (case k
                     1 (put p (bit-and (bit-shift-left x 2) 255))
                     2 (put p (bit-shift-right x 4))
                     3 (-> p (put (bit-shift-right x 10)) (put (bit-and (bit-shift-right x 2) 255)))
                     p))
        (let [u (nth us j) d (if (< u 128) (nth B64-OF-UNIT u) -1)]
          (cond (neg? d) (recur (inc j) x k p)
                (= k 3) (let [x (bit-or (bit-shift-left x 6) d)]
                          (recur (inc j) 0 0 (-> p (put (bit-shift-right x 16))
                                                 (put (bit-and (bit-shift-right x 8) 255)) (put (bit-and x 255)))))
                :else (recur (inc j) (bit-or (bit-shift-left x 6) d) (inc k) p)))))))

(defn from-b64
  "the binary of base64 text (characters outside the alphabet — padding, line breaks — are skipped; the host's
   eve.encoding plug when it has one, else from-b64-portable)"
  [s]
  (if e/b64->bytes (of-host (e/b64->bytes s)) (from-b64-portable s)))
