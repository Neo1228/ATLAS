#!/usr/bin/env bash
# ProductSearchRelevanceIntegrationTest(Testcontainers)를 실행하고 skipped 가 0 인지 확인한다. 측정 잠금을 쥔 동안에만 실행한다.
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"; cd "$ROOT" || exit 1
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock" TESTCONTAINERS_RYUK_DISABLED=true
docker info --format 'docker server {{.ServerVersion}} api {{.Driver}}' 2>&1 | head -1
./gradlew --no-daemon --console=plain :Atlas-application:cleanTest :Atlas-application:test --no-build-cache --tests "*ProductSearchRelevanceIntegrationTest" -i 2>&1 \
  | grep -E "search relevance|search probe|BUILD" | head -20
python3 - <<'PY'
import re, sys
t = open("Atlas-application/build/test-results/test/TEST-com.atlas.catalog.ProductSearchRelevanceIntegrationTest.xml", encoding="utf8").read()
m = re.search(r'tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', t)
print("RELEVANCE_IT tests=%s skipped=%s failures=%s errors=%s" % m.groups())
sys.exit(0 if (m[2], m[3], m[4]) == ("0", "0", "0") else 1)
PY
