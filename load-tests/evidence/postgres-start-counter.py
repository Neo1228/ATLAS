#!/usr/bin/env python3
"""PostgreSQL 18.6 container start events를 node_exporter textfile로 내보낸다.

사용: postgres-start-counter.py <textfile.prom>
Docker socket의 container start event를 구독해 테스트 중 시작된 postgres:18.6 컨테이너 수를 누적한다.
"""
import json
import pathlib
import subprocess
import sys

if len(sys.argv) != 2:
    raise SystemExit("usage: postgres-start-counter.py <textfile.prom>")

target = pathlib.Path(sys.argv[1])
count = 0


def write(value):
    tmp = target.with_suffix(".prom.tmp")
    tmp.write_text(
        "# HELP atlas_evidence_postgres_container_starts_total postgres:18.6 container start events on the Docker socket\n"
        "# TYPE atlas_evidence_postgres_container_starts_total counter\n"
        f'atlas_evidence_postgres_container_starts_total{{image="postgres:18.6"}} {value}\n',
        encoding="utf-8")
    tmp.replace(target)


write(0)
process = subprocess.Popen(
    ["docker", "events", "--format", "{{json .}}", "--filter", "type=container", "--filter", "event=start"],
    stdout=subprocess.PIPE, text=True, bufsize=1)
for line in process.stdout:
    try:
        event = json.loads(line)
    except ValueError:
        continue
    image = event.get("Actor", {}).get("Attributes", {}).get("image", "")
    if image.startswith("postgres:18.6"):
        count += 1
        write(count)
