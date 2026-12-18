#!/usr/bin/env bash
# Simulateur hors jeu du POC pcm (voir PcmSim.java). Compile le VRAI PcmAnalyzer du plugin avec le
# simulateur (JDK seul, pas de Maven ni de Bukkit), puis le lance depuis la racine du depot.
#   tools/pcm/sim.sh <source> [--model client|ideal] [--voices 24] [--seconds 20] ...
set -euo pipefail
cd "$(dirname "$0")/../.."
CLS=tools/pcm/out/classes
mkdir -p "$CLS"
javac -nowarn -d "$CLS" src/main/java/ovh/futiax/minecraftvideo/pcm/PcmAnalyzer.java tools/pcm/PcmSim.java
exec java -cp "$CLS" ovh.futiax.minecraftvideo.pcm.PcmSim "$@"
