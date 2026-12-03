#!/bin/bash
# museum-jvm.sh <tree> <n> [probe]
S="$(cd "$(dirname "$0")" && pwd)"
if [ -n "$3" ]; then ONLY="\"$3\""; else ONLY=nil; fi
cd "$1" && exec clojure -J-Xmx4g -Sdeps "{:aliases {:pv {:extra-paths [\"test\" \"$S\"] :jvm-opts [\"--add-opens\" \"java.base/java.lang=ALL-UNNAMED\" \"--enable-native-access=ALL-UNNAMED\"]}}}" -M:pv -e "
(require 'eve.museum)
(let [mx (java.lang.management.ManagementFactory/getThreadMXBean)]
  (eve.museum/run! $2 {:alloc-fn (fn [] (.getCurrentThreadAllocatedBytes ^com.sun.management.ThreadMXBean mx)) :only $ONLY}))
(shutdown-agents) (System/exit 0)"
