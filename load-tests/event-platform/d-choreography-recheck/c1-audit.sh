#!/usr/bin/env bash
# C1(데이터 소유권 분리) 재판정(EXP-192): atlas-application Flyway migration 전체를 번호순으로 PostgreSQL 18.6 에 적용한 뒤
# scripts/coupling-audit.py fk 를 실행한다. measure-lock.sh 보유 구간에서만 실행한다(컨테이너 1개, 약 1분).
#
#   bash c1-audit.sh <tag>      표준 출력에 Markdown 표
set -euo pipefail
tag="${1:?usage: c1-audit.sh <tag>}"
root="$(cd "$(dirname "$0")/../../.." && pwd)"
name="atlas-ev-c1-$tag"
cleanup() { docker rm -f "$name" >/dev/null 2>&1 || true; }
trap cleanup EXIT
docker run -d --name "$name" --label "atlasexp=$tag" -e POSTGRES_USER=atlas -e POSTGRES_PASSWORD=atlas-local-only \
  -e POSTGRES_DB=atlas postgres:18.6 >/dev/null
for _ in $(seq 1 60); do docker exec "$name" pg_isready -U atlas -d atlas >/dev/null 2>&1 && break; sleep 1; done
sleep 2
mig="$root/atlas-application/src/main/resources/db/migration"
count=0
for f in $(ls "$mig" | sort -t V -k2 -n); do
  docker exec -i "$name" psql -X -q -v ON_ERROR_STOP=1 -U atlas -d atlas <"$mig/$f" >/dev/null
  count=$((count + 1))
done
echo "- 적용 migration ${count}개(atlas-application), $(docker exec "$name" psql -X -At -U atlas -d atlas -c "select version()")"
echo
python3 "$root/scripts/coupling-audit.py" fk --container "$name" --database atlas
