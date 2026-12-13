#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
javac --release 8 -d "$work" src/local/scout/drop/{SendGate,RadioQueue,ReceiveGate}.java tests/SendLifecycleTest.java
java -cp "$work" local.scout.drop.SendLifecycleTest
