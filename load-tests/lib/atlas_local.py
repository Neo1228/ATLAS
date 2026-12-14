"""로컬 산출물 루트(ATLAS_LOCAL)의 단일 정의(Python 쪽). 셸 쪽은 atlas-local.sh.

wt(worktree), out(측정 원자료), cache(캡처·에셋 캐시), tmp(임시 파일) 하위 구조는 셸 쪽과 같다.
기본값은 주 저장소의 .local(.gitignore 대상)이며 worktree 에서 실행해도 주 저장소 쪽을 가리킨다.
"""
import os
import subprocess


def _root():
    env = os.environ.get('ATLAS_LOCAL')
    if env:
        return env
    here = os.path.dirname(os.path.abspath(__file__))
    common = subprocess.check_output(
        ['git', '-C', here, 'rev-parse', '--path-format=absolute', '--git-common-dir'], text=True).strip()
    return os.path.join(os.path.dirname(common), '.local')


ROOT = _root()


def path(*parts):
    return os.path.join(ROOT, *parts)
