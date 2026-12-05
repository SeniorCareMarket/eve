# WIRE.md change note — the codec fold (trunk audit entry 4 × entry 7, Nov 14 2026)

For collation into `doc/network-atoms/WIRE.md` §7 (VSNP). One wire-visible change, inside the
root blob's entry forms; the blob framing (magic, XXH3-128 key order, frame/unframe) is unchanged,
and the broker/store layers are form-agnostic (key → bytes) and untouched.

1. **Scalar entries are the trunk's canonical scalar bytes** (eve.codec/value->eve-bytes), not the
   hand-copied fast-tag forms. Byte forms change for: nil (was [0xEE 0xDB 0], now empty), keyword and
   symbol (dedicated trunk tags 0x07–0x0D), and integers outside int32 (trunk INT64 tag 0x0F; the old
   hand copy used tag 7 with the same 8-byte little-endian payload). int32, double, string, boolean
   and char forms are byte-identical to before.

A second change of the fold — a collection entry as one reference to a whole trunk image of the entry — is
deleted (2026-12-05): a collection entry is its root block's 64-byte kernel slot, and every block of the collection is
its own blob under its key (WIRE.md §7). Its readers' refusal of the band roots before it (`:legacy-band-root`) went
with it.
