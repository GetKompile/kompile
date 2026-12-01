#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "${REPO_ROOT}/release/aws"
python3 -m unittest -v test_release
cd "${REPO_ROOT}"
bash kompile-dist/src/test/scripts/jbang-zero-jdk-launcher-test.sh
