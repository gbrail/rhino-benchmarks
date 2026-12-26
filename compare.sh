#!/bin/sh
# Compare benchmark result files with the Bazel-built compare tool.
#
# Build first (bazel build //:compare), then:
#   ./compare.sh <baseline.json> <candidate.json> [...]
#   ./compare.sh --json out.json --fail-pct 4 baseline.json candidate.json
#
# The first file is the baseline; the rest are candidate visits. Exits nonzero
# if any benchmark regresses by --fail-pct (default 4) or more.
#
# (Historical note: this used to invoke gradle. Bazel is canonical; see AGENTS.md.)
if [ $# -lt 2 ]
then
  echo "Usage: compare [--json out.json] [--fail-pct N] [--noisy-pct N] <baseline.json> <candidate.json> [...]"
  exit 2
fi
exec bazel-bin/compare "$@"