# EXP-192 서비스 컨테이너 이미지. saga 하네스(EXP-183)와 같은 코드(saga.py, schema.sql)에 컨테이너 PID 1(entry.py)만 더한다.
# Colima는 $HOME만 VM과 공유하므로 /tmp worktree에서도 빌드되도록 bind mount 대신 이미지에 복사한다.
# 빌드 context는 load-tests/ 이다: docker build -f event-platform/d-choreography-recheck/Dockerfile load-tests
FROM python:3.13-slim
RUN pip install --no-cache-dir "psycopg[binary]==3.2.9" "confluent-kafka==2.11.1"
WORKDIR /harness
COPY saga-patterns/saga.py saga-patterns/schema.sql /harness/
COPY event-platform/d-choreography-recheck/entry.py /harness/entry.py
