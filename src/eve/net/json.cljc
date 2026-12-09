(ns eve.net.json
  "JSON for the broker's small wire bodies (eve/doc/network-atoms/WIRE.md §2) in portable cljc: objects as maps with
   string keys, arrays as vectors, strings, numbers, true / false / null (nil). No host JSON library;
   a host may override `write-str` / `read-str` with its own.

   THE TEXT BY INDEX (U2, 2026-12-09): the reader and the writer's escape walk the text one index at a time through
   eve.encoding's unit-count / unit-at / unit-slice — the host's own string indexing: a UTF-16 unit on the JVM,
   JavaScript, the CLR and Dart, a code point on Python, a UTF-8 byte on ValueScript — and cut every run whole, so no vector of the text's units is
   built and no seq made a character. JSON's own characters are ASCII, the same number in every one of those indexings,
   and a run is cut whole, whatever its characters. (A CPU profile of a live mirror click, 2026-12-09: 8.2 s of 45 s in
   this reader over eve.encoding/utf16-units, parsing /presign answers.) A host whose strings have no constant-time
   index (eve.encoding/unit-at nil: the BEAM, Go, jank, let-go) reads the text's utf16-units vector by index instead."
  (:refer-clojure :exclude [long])
  (:require [eve.host :refer [long]]
            [eve.encoding :as e]))

(def ^:private HEX "0123456789abcdef")

;; ── the text: a count, a unit at an index, a run cut whole ───────────────────────────────────────────────────────
;; {:n the indexes, :at (fn [i]) the unit at i, :cut (fn [from to]) the string of [from, to)}

(defn- units->string
  "the string of UTF-16 units (a surrogate pair one code point; a lone surrogate stands as itself)"
  [us]
  (let [n (count us)]
    (e/code-points->string
      (loop [i 0 out []]
        (if (>= i n)
          out
          (let [c (nth us i) d (when (< (inc i) n) (nth us (inc i)))]
            (if (and (>= c 0xD800) (<= c 0xDBFF) d (>= d 0xDC00) (<= d 0xDFFF))
              (recur (+ i 2) (conj out (+ 0x10000 (* (- c 0xD800) 1024) (- d 0xDC00))))
              (recur (inc i) (conj out c)))))))))

(defn- text [s]
  (if-let [ua e/unit-at]
    (let [sl e/unit-slice] {:n (e/unit-count s) :at (fn [i] (ua s i)) :cut (fn [from to] (sl s from to))})
    (let [us (e/utf16-units s)]
      {:n (count us) :at (fn [i] (nth us i)) :cut (fn [from to] (units->string (subvec us from to)))})))

;; ── the writer ───────────────────────────────────────────────────────────────────────────────────────────────────

(defn- esc-of
  "the escape of unit i, or nil for a unit that stands as itself"
  [i]
  (cond (= i 34) "\\\"" (= i 92) "\\\\"
        (= i 10) "\\n" (= i 13) "\\r" (= i 9) "\\t"
        (< i 32) (str "\\u00" (nth HEX (quot i 16)) (nth HEX (mod i 16)))
        :else nil))

(defn- esc [s]
  ;; by index: a string with nothing to escape — a key, a lease id, a base64 blob: most of the wire — is its own text;
  ;; else its plain runs cut whole between the escapes
  (let [{:keys [n at cut]} (text s)
        first-esc (loop [i 0] (cond (>= i n) nil (let [c (at i)] (or (< c 32) (= c 34) (= c 92))) i :else (recur (inc i))))]
    (if (nil? first-esc)
      s
      (loop [i first-esc from 0 out []]
        (cond (>= i n) (apply str (conj out (cut from n)))
              (esc-of (at i)) (recur (inc i) (inc i) (conj out (cut from i) (esc-of (at i))))
              :else (recur (inc i) from out))))))

(def ^:private LONG-RANGE 9.2E18)   ;; a number this far from zero is a long's when it is integral (below 2^63)

(defn write-str
  "the JSON text of v: a map (keys named: a keyword's name, else str), a sequential, a string, a number, a boolean,
   nil; a keyword value is its name"
  [v]
  (cond (nil? v) "null"
        (true? v) "true"
        (false? v) "false"
        (string? v) (str "\"" (esc v) "\"")
        (keyword? v) (write-str (name v))
        ;; an integral number is written as its integer — never a double past a long's range, which (long v) refuses
        (number? v) (let [s (str v)]
                      (if (and (< (- LONG-RANGE) v LONG-RANGE) (= (count s) (count (str (long v)))) (== v (long v)))
                        (str (long v))
                        s))
        (map? v) (str "{" (apply str (interpose "," (map (fn [[k x]] (str (write-str (if (keyword? k) (name k) (str k))) ":" (write-str x))) v))) "}")
        (sequential? v) (str "[" (apply str (interpose "," (map write-str v))) "]")
        :else (throw (ex-info (str "json: cannot write " (pr-str v)) {:value v}))))

;; ── the reader ───────────────────────────────────────────────────────────────────────────────────────────────────
;; The reader is total: each step answers [value next-index], or nil when the text is not JSON there — so a caller that
;; wants "nil for malformed" needs no catch, and the shared code names no host's exception class (adapters/README.md, "eve is
;; portable"). read-str turns nil into its throw. A string is cut from the text whole when it holds no escape; one that
;; does is its runs cut whole and its escapes' units (a \u surrogate pair one code point), a number is folded from its
;; digits — no host's number parser.

(declare -value)

(defn- at "the unit at i of text t, or nil past the end" [t i] (when (< i (:n t)) ((:at t) i)))

(defn- ws [t i] (loop [i i] (let [c (at t i)] (if (and c (or (= c 32) (= c 9) (= c 10) (= c 13))) (recur (inc i)) i))))

(defn- hex-unit [u]
  (cond (nil? u) nil (<= 48 u 57) (- u 48) (<= 97 u 102) (- u 87) (<= 65 u 70) (- u 55) :else nil))

(defn- hex4 [t i]
  ;; the value of the four hex digits at i, or nil
  (loop [k 0 a 0] (if (= k 4) a (let [d (hex-unit (at t (+ i k)))] (when d (recur (inc k) (+ (* 16 a) d)))))))

(defn- flush-units "out with the pending escape units us as their string (nothing when there are none)" [out us]
  (if (seq us) (conj out (units->string us)) out))

(defn- -escaped-string [t i]
  ;; i at the opening quote of a string with an escape in it: [string next-index], or nil — its plain runs cut whole,
  ;; its escapes gathered as units (a \u surrogate pair, two escapes, one code point)
  (loop [i (inc i) from i us [] out []]
    (let [c (at t i)]
      (cond (nil? c) nil
            (= c 34) [(apply str (flush-units (if (< from i) (conj (flush-units out us) ((:cut t) from i)) out)
                                              (if (< from i) [] us)))
                      (inc i)]
            (= c 92) (let [out (if (< from i) (conj (flush-units out us) ((:cut t) from i)) out)
                           us (if (< from i) [] us)
                           e (at t (inc i))
                           u (case e
                               34 34 92 92 47 47 98 8 102 12 110 10 114 13 116 9
                               117 (hex4 t (+ i 2))
                               nil)]
                       (when u
                         (let [j (+ i (if (= e 117) 6 2))] (recur j j (conj us u) out))))
            (< c 32) nil                                  ;; a control character must be escaped
            :else (recur (inc i) from us out)))))

(defn- -string [t i]
  ;; i at the opening quote: [string next-index], or nil. A string with no escape in it (most of the wire) is cut from
  ;; the text in one piece
  (let [n (:n t) ua (:at t)
        j (loop [j (inc i)] (if (< j n) (let [c (ua j)] (if (and (not= c 34) (not= c 92) (>= c 32)) (recur (inc j)) j)) j))]
    (if (= 34 (at t j))
      [((:cut t) (inc i) j) (inc j)]
      (-escaped-string t i))))

(defn- digit [u] (when (and u (<= 48 u 57)) (- u 48)))

(defn- digits-end "the index past the digits from i" [t i] (loop [j i] (if (digit (at t j)) (recur (inc j)) j)))

(defn- fold-digits
  "the integer of the decimal digits [from, to) of t, continuing a — exact while it stays below 10^17 (a 64-bit long
   holds it on every host), a double past that"
  [t from to a]
  (loop [j from a a]
    (if (< j to)
      (let [d (digit (at t j))] (recur (inc j) (if (< a 100000000000000000) (+ (* 10 a) d) (+ (* 10.0 a) d))))
      a)))

(defn- pow10 [e] (loop [k 0 v 1.0] (if (< k e) (recur (inc k) (* v 10.0)) v)))

(defn- -number [t i]
  ;; JSON's grammar, strictly: -? (0 | [1-9][0-9]*) (. [0-9]+)? ([eE] [+-]? [0-9]+)?
  (let [minus? (= 45 (at t i))
        i0 (if minus? (inc i) i)
        i1 (digits-end t i0)
        int-ok? (and (< i0 i1) (or (= 1 (- i1 i0)) (not= 48 (at t i0))))
        frac? (= 46 (at t i1))
        f0 (inc i1)
        i2 (if frac? (digits-end t f0) i1)
        frac-ok? (or (not frac?) (< f0 i2))
        e? (contains? #{101 69} (at t i2))
        esign (when e? (at t (inc i2)))
        es (if (contains? #{43 45} esign) (inc (inc i2)) (inc i2))
        i3 (if e? (digits-end t es) i2)
        exp-ok? (or (not e?) (< es i3))]
    (when (and int-ok? frac-ok? exp-ok?)
      (if (and (not frac?) (not e?))
        (let [n (fold-digits t i0 i1 0)] [(if minus? (- n) n) i3])
        ;; a fraction: mantissa · 10^E, exact where both fit a double exactly (Clinger's fast path: under 2^53 and
        ;; |E| <= 22), the nearest double otherwise
        (let [m (if frac? (fold-digits t f0 i2 (fold-digits t i0 i1 0)) (fold-digits t i0 i1 0))
              x (* (if (= 45 esign) -1 1) (if e? (fold-digits t es i3 0) 0))
              ex (- x (if frac? (- i2 f0) 0))
              v (if (neg? ex) (/ (* 1.0 m) (pow10 (- ex))) (* (* 1.0 m) (pow10 ex)))]
          [(if minus? (- v) v) i3])))))

(def ^:private TRUE [116 114 117 101])
(def ^:private FALSE [102 97 108 115 101])
(def ^:private NULL [110 117 108 108])

(defn- -literal [t i word v]
  (when (every? (fn [k] (= (nth word k) (at t (+ i k)))) (range (count word))) [v (+ i (count word))]))

(defn- -value [t i]
  (let [i (ws t i) c (at t i)]
    (cond
      (nil? c) nil
      (= c 123) (loop [i (ws t (inc i)) m {}]
                  (if (and (empty? m) (= 125 (at t i)))   ;; a close only for {}: {"a":1,} is not JSON
                    [m (inc i)]
                    (let [[k i :as r] (when (= 34 (at t i)) (-string t i))
                          i (when r (ws t i))
                          [v i :as r2] (when (and r (= 58 (at t i))) (-value t (inc i)))
                          i (when r2 (ws t i))]
                      (cond (nil? r2) nil
                            (= 44 (at t i)) (recur (ws t (inc i)) (assoc m k v))
                            (= 125 (at t i)) [(assoc m k v) (inc i)]
                            :else nil))))
      (= c 91) (loop [i (ws t (inc i)) v []]
                 (if (and (empty? v) (= 93 (at t i)))   ;; a close only for []: [1,] is not JSON
                   [v (inc i)]
                   (let [[x i :as r] (-value t i)
                         i (when r (ws t i))]
                     (cond (nil? r) nil
                           (= 44 (at t i)) (recur (ws t (inc i)) (conj v x))
                           (= 93 (at t i)) [(conj v x) (inc i)]
                           :else nil))))
      (= c 34) (-string t i)
      (= c 116) (-literal t i TRUE true)
      (= c 102) (-literal t i FALSE false)
      (= c 110) (-literal t i NULL nil)
      :else (-number t i))))

(defn- -read [s]
  ;; [value] for JSON text, nil for anything else (trailing text included)
  (let [t (text s)
        [v i :as r] (-value t 0)]
    (when (and r (= (ws t i) (:n t))) [v])))

(defn read-str-or-nil
  "the value of JSON text (objects as string-keyed maps), or nil for text that is not JSON"
  [s]
  (first (-read s)))

(defn read-str
  "the value of JSON text (objects as string-keyed maps); throws on malformed text"
  [s]
  (let [r (-read s)]
    (when (nil? r) (throw (ex-info "json: malformed text" {:length (count s)})))
    (first r)))
