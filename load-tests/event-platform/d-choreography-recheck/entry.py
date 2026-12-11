#!/usr/bin/env python3
"""EXP-192 서비스 컨테이너의 PID 1. 구동기(run.py)가 쓰는 $OUT/current 가 가리키는 run 폴더의 env.json 을 읽어
이 컨테이너가 맡은 role(ROLES 환경 변수, '+'로 구분)을 saga.py 로 실행한다.

- saga.py 의 supervise 와 같은 재시작 규칙: 종료 코드 137(주입 kill)이면 RESTART_DELAY_S 뒤 ARMED=0 으로 재시작
- docker kill 로 컨테이너가 죽었다 다시 시작해도 같은 run 폴더에서 role 을 다시 띄운다(무장 표식이 있으면 ARMED=0)
- run 폴더에 stop 파일이 생기면 role 을 모두 종료하고 다음 current 를 기다린다
- 주입 지점 무장은 INSTANCE 가 1 인 컨테이너만(같은 role 컨테이너가 둘이어도 kill 은 한 곳)
- 패턴 (a)는 HTTP 단계 서비스를 INSTANCE 1 컨테이너만 쓰므로 INSTANCE 2 는 유휴
"""
import json
import os
import subprocess
import sys
import time

E = os.environ
OUT = E.get('OUT_ROOT', '/out')
ROLES = E.get('ROLES', '').split('+')
INSTANCE = E.get('INSTANCE', '1')
NAME = E.get('SERVICE_NAME', 'unknown')


def read_run():
    try:
        with open(f'{OUT}/current') as handle:
            path = handle.read().strip()
        with open(f'{path}/env.json') as handle:
            return path, json.load(handle)
    except (OSError, ValueError):
        return None, None


def actual_role(role, pattern):
    return 'order' if role == 'orch' and pattern == 'c' else role


def spawn(path, run_env, role):
    marker = f'{path}/armed.{NAME}.{role}'
    armed = (run_env.get('CRASH_ROLE') == actual_role(role, run_env['PATTERN']) and INSTANCE == '1'
             and not os.path.exists(marker) and role != 'client')
    if armed:
        open(marker, 'w').close()
    env = dict(E, **run_env, ROLE=actual_role(role, run_env['PATTERN']), ARMED='1' if armed else '0', INSTANCE=INSTANCE)
    return subprocess.Popen([sys.executable, '/harness/saga.py', 'role'], env=env)


def main():
    active, procs, restart_at = None, {}, {}
    while True:
        path, run_env = read_run()
        if path != active:
            for p in procs.values():
                p.kill()
            procs, restart_at, active = {}, {}, path
        if not path or os.path.exists(f'{path}/stop') or (run_env['PATTERN'] == 'a' and INSTANCE != '1'):
            for p in procs.values():
                p.kill()
            procs = {}
            time.sleep(0.2)
            continue
        delay = float(run_env.get('RESTART_DELAY_S', '2'))
        for role in ROLES:
            p = procs.get(role)
            if p is not None:
                code = p.poll()
                if code is None:
                    continue
                del procs[role]
                if role == 'client' and code == 0:
                    open(f'{path}/client.done', 'w').close()    # 부하 생성이 끝났다. 컨테이너가 다시 떠도 재실행하지 않는다
                    continue
                restart_at[role] = time.time() + (delay if code == 137 else 0)
            if role == 'client' and os.path.exists(f'{path}/client.done'):
                continue
            if role not in procs and time.time() >= restart_at.get(role, 0):
                procs[role] = spawn(path, run_env, role)
        time.sleep(0.2)


if __name__ == '__main__':
    main()
