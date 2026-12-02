#!/bin/bash
# museum-host.sh <host> <tree> <n> : the eve museum on one host (bb jolt nbb lpy jank glj)
S="$(cd "$(dirname "$0")" && pwd)" M=$S
H=$1; T=$2; N=$3; cd "$T" || exit 2
roots () { bb -e "(require '[clojure.string :as str]) (let [h (clojure.edn/read-string (slurp \"hosts.edn\"))] (println (str/join \"$2\" (map (fn [r] (str (babashka.fs/absolutize r))) (concat [\"src\"] (get h $1) [\"test\"])))))"; }
if [ -n "$4" ]; then ONLY="\"$4\""; else ONLY=nil; fi
FORM="(require 'eve.museum) (eve.museum/run! $N {:only $ONLY})"
case $H in
  bb)   exec bb -cp "$(roots :bb :):$M" -e "$FORM" ;;
  jolt) mkdir -p target/jolt-cwd; cd target/jolt-cwd && exec jolt -Scp "$(cd $T && roots :jolt :):$M" -e "$FORM" ;;
  nbb)  exec env PATH="$T/node_modules/.bin:/home/user/eve/node_modules/.bin:$PATH" nbb --classpath "$(roots :nbb :):$M" -e "$FORM" ;;
  lpy)  ARGS=$(roots :lpy " " | tr ' ' '\n' | tac | sed 's/^/-p /' | tr '\n' ' '); exec env PYTHONPYCACHEPREFIX=${TMPDIR:-/tmp}/eve-museum-lpycache basilisp run -p $M $ARGS -c "$FORM" ;;
  jank) MP="$(roots :jank :):$T/adapters/completion/jank/test:$T/adapters/slab-io/test:$M"; exec env LC_ALL=en_US.UTF-8 jank --module-path "$MP" run-main eve.museum -- $N ;;
  glj)  exec env GLJ_CLASSPATH="$(roots :glj :):$M" "${GLJ_EVE:-$T/target/glj-eve/glj-eve}" -e "$FORM" ;;
esac
