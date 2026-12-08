(ns eve.xxh3
  "eve's xxh3 feature (adapters/README.md) on the JVM and babashka: XXH3-128 (seed 0) over the host's 64-bit longs —
   the native form of eve.hamt-util's portable XXH3-128, which carries each u64 as two u32 limbs. eve.hamt-util
   registers what xxh3-128-over makes (register-xxh3-128-impl!) over ITS secret, so the secret has one definition.
   The KAT suite (test/eve/xxh3_kat_test.cljc) holds this to the reference digests and to the portable digest, byte
   for byte, at every length path (0, 1-3, 4-8, 9-16, 17-128, 129-240, the striped long path, multi-block).
   Reads are ByteBuffer absolute little-endian loads; the 64x64->128 product is Math/multiplyHigh, made unsigned.
   Written for both hosts: babashka interprets it (no VarHandle, no deftype), the JVM compiles it to primitive longs."
  (:import [java.nio ByteBuffer ByteOrder]))

(set! *warn-on-reflection* true)

;; XXH3's primes, as signed longs (the u64 constant's two's complement)
(def ^:private ^:const P1 -7046029288634856825)   ;; 0x9E3779B185EBCA87
(def ^:private ^:const P2 -4417276706812531889)   ;; 0xC2B2AE3D27D4EB4F
(def ^:private ^:const P3 1609587929392839161)    ;; 0x165667B19E3779F9
(def ^:private ^:const P4 -8796714831421723037)   ;; 0x85EBCA77C2B2AE63
(def ^:private ^:const P5 2870177450012600261)    ;; 0x27D4EB2F165667C5
(def ^:private ^:const MX1 1609587791953885689)   ;; 0x165667919E3779F9
(def ^:private ^:const MX2 -6939452855193903323)  ;; 0x9FB21C651E98DF25
(def ^:private ^:const P32-1 0x9E3779B1)
(def ^:private ^:const P32-2 0x85EBCA77)
(def ^:private ^:const P32-3 0xC2B2AE3D)
(def ^:private ^:const M32 0xFFFFFFFF)

(defn- le ^ByteBuffer [^bytes b] (.order (ByteBuffer/wrap b) ByteOrder/LITTLE_ENDIAN))
(defn- r64 ^long [^ByteBuffer b ^long off] (.getLong b (int off)))
(defn- r32 ^long [^ByteBuffer b ^long off] (bit-and (long (.getInt b (int off))) M32))

(defn- mulhi
  "the high 64 bits of the unsigned 128-bit product"
  ^long [^long a ^long b]
  (unchecked-add (Math/multiplyHigh a b)
                 (unchecked-add (bit-and (bit-shift-right a 63) b) (bit-and (bit-shift-right b 63) a))))

(defn- fold64 ^long [^long a ^long b] (bit-xor (unchecked-multiply a b) (mulhi a b)))
(defn- xs ^long [^long h ^long s] (bit-xor h (unsigned-bit-shift-right h s)))
(defn- av64 ^long [^long h] (-> h (xs 33) (unchecked-multiply P2) (xs 29) (unchecked-multiply P3) (xs 32)))
(defn- av3 ^long [^long h] (-> h (xs 37) (unchecked-multiply MX1) (xs 32)))

(defn- mix16b ^long [^ByteBuffer in ^long off ^ByteBuffer s ^long so]
  (fold64 (bit-xor (r64 in off) (r64 s so))
          (bit-xor (r64 in (unchecked-add off 8)) (r64 s (unchecked-add so 8)))))

(defmacro ^:private mix32b!
  "XXH3's 32-byte mix over the two-long accumulator acc (low, high)"
  [acc in s o1 o2 so]
  `(let [o1# (long ~o1) o2# (long ~o2) so# (long ~so) a# ~acc]
     (aset ^"[J" a# 0 (bit-xor (unchecked-add (aget ^"[J" a# 0) (mix16b ~in o1# ~s so#))
                                (unchecked-add (r64 ~in o2#) (r64 ~in (unchecked-add o2# 8)))))
     (aset ^"[J" a# 1 (bit-xor (unchecked-add (aget ^"[J" a# 1) (mix16b ~in o2# ~s (unchecked-add so# 16)))
                                (unchecked-add (r64 ~in o1#) (r64 ~in (unchecked-add o1# 8)))))))

(defn- digest
  "16 bytes, big-endian, the high word first (eve.hamt-util's digest layout)"
  ^bytes [^long hi ^long lo]
  (let [out (byte-array 16)]
    (doto (ByteBuffer/wrap out) (.putLong (int 0) hi) (.putLong (int 8) lo))
    out))

(defn- mid-final
  "the 17-240 paths' finish from the accumulator"
  ^bytes [^longs acc ^long len]
  (let [a0 (aget acc 0) a1 (aget acc 1)
        hi (unchecked-add (unchecked-add (unchecked-multiply a0 P1) (unchecked-multiply a1 P4))
                          (unchecked-multiply len P2))]
    (digest (unchecked-negate (av3 hi)) (av3 (unchecked-add a0 a1)))))

(defn- len-1to3 ^bytes [^bytes b ^long len ^ByteBuffer s]
  (let [c1 (bit-and (long (aget b 0)) 0xFF)
        c2 (bit-and (long (aget b (int (bit-shift-right len 1)))) 0xFF)
        c3 (bit-and (long (aget b (int (dec len)))) 0xFF)
        cl (bit-or (bit-shift-left c1 16) (bit-shift-left c2 24) c3 (bit-shift-left len 8))
        ch (bit-and (long (Integer/rotateLeft (Integer/reverseBytes (unchecked-int cl)) 13)) M32)]
    (digest (av64 (bit-xor ch (bit-xor (r32 s 8) (r32 s 12))))
            (av64 (bit-xor cl (bit-xor (r32 s 0) (r32 s 4)))))))

(defn- len-4to8 ^bytes [^ByteBuffer in ^long len ^ByteBuffer s]
  (let [keyed (bit-xor (unchecked-add (r32 in 0) (bit-shift-left (r32 in (- len 4)) 32))
                       (bit-xor (r64 s 16) (r64 s 24)))
        m (unchecked-add P1 (bit-shift-left len 2))
        lo (unchecked-multiply keyed m)
        hi (unchecked-add (mulhi keyed m) (bit-shift-left lo 1))
        lo (bit-xor lo (unsigned-bit-shift-right hi 3))
        lo (-> lo (xs 35) (unchecked-multiply MX2) (xs 28))]
    (digest (av3 hi) lo)))

(defn- len-9to16 ^bytes [^ByteBuffer in ^long len ^ByteBuffer s]
  (let [in-lo (r64 in 0)
        in-hi (bit-xor (r64 in (- len 8)) (bit-xor (r64 s 48) (r64 s 56)))
        x (bit-xor (bit-xor in-lo (r64 in (- len 8))) (bit-xor (r64 s 32) (r64 s 40)))
        mlo (unchecked-add (unchecked-multiply x P1) (bit-shift-left (dec len) 54))
        mhi (unchecked-add (mulhi x P1)
                           (unchecked-add in-hi (unchecked-multiply (bit-and in-hi M32) (dec P32-2))))
        mlo (bit-xor mlo (Long/reverseBytes mhi))
        hlo (unchecked-multiply mlo P2)
        hhi (unchecked-add (mulhi mlo P2) (unchecked-multiply mhi P2))]
    (digest (av3 hhi) (av3 hlo))))

(defn- len-17to128 ^bytes [^ByteBuffer in ^long len ^ByteBuffer s]
  (let [acc (long-array [(unchecked-multiply len P1) 0])]
    (when (> len 32)
      (when (> len 64)
        (when (> len 96) (mix32b! acc in s 48 (- len 64) 96))
        (mix32b! acc in s 32 (- len 48) 64))
      (mix32b! acc in s 16 (- len 32) 32))
    (mix32b! acc in s 0 (- len 16) 0)
    (mid-final acc len)))

(defn- len-129to240 ^bytes [^ByteBuffer in ^long len ^ByteBuffer s]
  (let [acc (long-array [(unchecked-multiply len P1) 0])]
    (loop [i 0] (when (< i 4) (mix32b! acc in s (* 32 i) (+ (* 32 i) 16) (* 32 i)) (recur (inc i))))
    (aset acc 0 (av3 (aget acc 0)))
    (aset acc 1 (av3 (aget acc 1)))
    (let [rounds (quot len 32)]
      (loop [i 4] (when (< i rounds) (mix32b! acc in s (* 32 i) (+ (* 32 i) 16) (+ 3 (* 32 (- i 4)))) (recur (inc i)))))
    (mix32b! acc in s (- len 16) (- len 32) 103)
    (mid-final acc len)))

(defmacro ^:private accumulate-512!
  "one 64-byte stripe at in+off into the eight-long accumulator, under the secret at so"
  [acc in off s so]
  `(let [a# ~acc off# (long ~off) so# (long ~so)]
     (loop [i# 0]
       (when (< i# 8)
         (let [v# (r64 ~in (+ off# (* 8 i#)))
               k# (bit-xor v# (r64 ~s (+ so# (* 8 i#))))
               j# (bit-xor i# 1)]
           (aset ^"[J" a# j# (unchecked-add (aget ^"[J" a# j#) v#))
           (aset ^"[J" a# i# (unchecked-add (aget ^"[J" a# i#)
                                             (unchecked-multiply (bit-and k# M32) (unsigned-bit-shift-right k# 32))))
           (recur (inc i#)))))))

(defn- accumulate
  "stripes stripes from in+off, the secret advancing 8 bytes a stripe"
  [^longs acc ^ByteBuffer in ^ByteBuffer s stripes off]
  (let [stripes (long stripes) off (long off)]
    (loop [n 0]
      (when (< n stripes)
        (accumulate-512! acc in (+ off (* 64 n)) s (* 8 n))
        (recur (inc n))))))

(defn- merge-accs ^long [^longs acc ^ByteBuffer s ^long so ^long start]
  (loop [i 0 r start]
    (if (< i 4)
      (recur (inc i)
             (unchecked-add r (fold64 (bit-xor (aget acc (* 2 i)) (r64 s (+ so (* 16 i))))
                                      (bit-xor (aget acc (inc (* 2 i))) (r64 s (+ so (* 16 i) 8))))))
      (av3 r))))

(defn- len-long ^bytes [^ByteBuffer in ^long len ^ByteBuffer s]
  (let [acc (long-array [P32-3 P1 P2 P3 P4 P32-2 P5 P32-1])
        blocks (quot (dec len) 1024)]
    (loop [n 0]
      (when (< n blocks)
        (accumulate acc in s 16 (* n 1024))
        (loop [i 0]
          (when (< i 8)
            (let [a (aget acc i)
                  a (bit-xor (xs a 47) (r64 s (+ 128 (* 8 i))))]
              (aset acc i (unchecked-multiply a P32-1))
              (recur (inc i)))))
        (recur (inc n))))
    (accumulate acc in s (quot (- (dec len) (* blocks 1024)) 64) (* blocks 1024))
    (accumulate-512! acc in (- len 64) s 121)
    (digest (merge-accs acc s 117 (bit-not (unchecked-multiply len P2)))
            (merge-accs acc s 11 (unchecked-multiply len P1)))))

(defn xxh3-128-over
  "XXH3-128 (seed 0) under the given 192-byte secret (eve.hamt-util's): byte array -> its 16-byte digest, big-endian,
   high word first — eve.hamt-util's digest, byte for byte."
  [^bytes secret]
  (let [s (le (aclone secret))]
    (fn xxh3-128 [^bytes b]
      (let [len (long (alength b))
            in (le b)]
        (cond
          (zero? len) (digest (av64 (bit-xor (r64 s 80) (r64 s 88))) (av64 (bit-xor (r64 s 64) (r64 s 72))))
          (<= len 3) (len-1to3 b len s)
          (<= len 8) (len-4to8 in len s)
          (<= len 16) (len-9to16 in len s)
          (<= len 128) (len-17to128 in len s)
          (<= len 240) (len-129to240 in len s)
          :else (len-long in len s))))))
