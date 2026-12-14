#!/bin/bash
# 로컬 산출물 루트(ATLAS_LOCAL)의 단일 정의. 모든 측정·캡처 스크립트가 source 한다.
#   $ATLAS_LOCAL/wt     worktree
#   $ATLAS_LOCAL/out    측정 원자료 (종류별 하위 디렉터리)
#   $ATLAS_LOCAL/cache  캡처·에셋 캐시
#   $ATLAS_LOCAL/tmp    임시 파일
# 기본값은 주 저장소의 .local (.gitignore 대상). worktree 에서 실행해도 주 저장소 쪽을 가리킨다.
# Colima 는 $HOME 아래만 bind mount 하므로 ATLAS_LOCAL 을 바꿀 때도 $HOME 아래로 둔다.
if [ -z "${ATLAS_LOCAL:-}" ]; then
  _atlas_common=$(git -C "$(dirname "${BASH_SOURCE[0]}")" rev-parse --path-format=absolute --git-common-dir) || return 1
  ATLAS_LOCAL="$(dirname "$_atlas_common")/.local"
  unset _atlas_common
fi
export ATLAS_LOCAL
