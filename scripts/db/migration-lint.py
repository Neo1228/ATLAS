#!/usr/bin/env python3
"""Flyway 마이그레이션이 데이터가 쌓인 운영 DB의 트래픽을 막는지 PR 단계에서 정적 검사한다.

근거와 측정: docs/03-experiments/EXP-188-online-migration-lock-safety.md

  python3 scripts/db/migration-lint.py --base origin/main            # PR이 추가한 파일만 검사
  python3 scripts/db/migration-lint.py --base HEAD^1                 # CI(pull_request 병합 ref): 첫 부모가 최신 기준 브랜치
  python3 scripts/db/migration-lint.py --base origin/main --open-prs  # 열린 PR의 같은 Flyway 번호도 검사(gh 필요)
  python3 scripts/db/migration-lint.py --audit                        # 저장소의 모든 마이그레이션을 보고(종료코드 0)

규칙(전부 "기존 표" 대상: 같은 PR의 새 마이그레이션이 만든 표는 비어 있으므로 제외)
  create-index           CONCURRENTLY 없는 CREATE INDEX (SHARE 잠금, 쓰기 차단)
  concurrency-config     CONCURRENTLY를 쓰는데 모듈 application.yml에 spring.flyway.postgresql.transactional-lock: false 없음
                         (Flyway 11 기본값은 자기 advisory-lock 트랜잭션을 기다리며 영구 정지, EXP-188 H11)
  mixed-concurrently     한 파일에 CONCURRENTLY 문장과 다른 문장이 섞임 (Flyway가 거부, 파일을 나눈다)
  add-constraint         NOT VALID 없는 ADD CHECK/FOREIGN KEY, 기존 표에 REFERENCES 열 추가 (ACCESS EXCLUSIVE 아래 scan)
  add-unique             ADD UNIQUE/PRIMARY KEY (USING INDEX 아님): ACCESS EXCLUSIVE 아래 인덱스 빌드
  alter-column-type      ALTER COLUMN ... TYPE (재작성 가능)
  set-not-null           같은 파일에 앞선 검증된 CHECK (col IS NOT NULL)가 없는 SET NOT NULL
  add-column-rewrite     GENERATED ... STORED 또는 휘발성 DEFAULT 열 추가 (표 재작성)
  multi-table-lock       한 파일이 기존 표 둘 이상을 ALTER (ACCESS EXCLUSIVE를 커밋까지 쥔 채 다음 표를 기다려 앱 트랜잭션과 교착, EXP-188 H13)
  bulk-dml               기존 표의 UPDATE/DELETE (행 잠금, 앞선 ALTER의 ACCESS EXCLUSIVE를 커밋까지 연장)
  validate-same-tx       NOT VALID 제약과 VALIDATE CONSTRAINT가 한 파일(한 트랜잭션)에 있음 (NOT VALID의 이점 소멸)
  version-duplicate      같은 디렉터리에 같은 Flyway 번호
  version-order          기준 브랜치의 최대 번호 이하의 새 번호 (Flyway validate가 거부)
  version-collision      열린 PR이 같은 번호를 추가 (--open-prs)
  immutable-migration    이미 병합된 마이그레이션의 수정·삭제·이름 변경 (checksum 불일치)

허용 주석(사유 필수):
  -- migration-lint: allow <규칙>[,<규칙>] -- <사유>        바로 다음 문장에 적용
  -- migration-lint: allow-file <규칙>[,<규칙>] -- <사유>   파일 전체에 적용
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass, field

MIGRATION_RE = re.compile(r"^(?P<dir>.*/db/migration)/V(?P<ver>\d+)__(?P<name>.+)\.sql$")
ALLOW_RE = re.compile(r"migration-lint:\s*(allow|allow-file)\s+([a-z0-9,\- ]+?)\s*--\s*(\S.*)$")
VOLATILE_DEFAULT = re.compile(r"\b(random|gen_random_uuid|uuidv7|uuidv4|clock_timestamp|timeofday|nextval|"
                              r"txid_current|pg_current_xact_id|statement_timestamp)\s*\(", re.I)


@dataclass
class Finding:
    file: str
    line: int
    rule: str
    message: str

    def text(self) -> str:
        return f"{self.file}:{self.line}: [{self.rule}] {self.message}"


@dataclass
class Stmt:
    text: str                 # 주석 제거, 문자열·달러 인용 본문은 마스킹
    line: int
    comments: list = field(default_factory=list)
    bodies: list = field(default_factory=list)   # 달러 인용 본문(DO 블록 재귀 검사용)


def split_statements(sql: str) -> tuple[list[Stmt], list[tuple[int, str]]]:
    """문장 분리. 주석, 문자열, 달러 인용, 인용 식별자를 올바르게 건너뛴다."""
    stmts: list[Stmt] = []
    all_comments: list[tuple[int, str]] = []
    buf: list[str] = []
    bodies: list[str] = []
    pending: list[str] = []
    line = 1
    stmt_line = 1
    i, n = 0, len(sql)

    def flush():
        nonlocal buf, bodies, pending, stmt_line
        text = "".join(buf).strip()
        if text:
            stmts.append(Stmt(re.sub(r"\s+", " ", text), stmt_line, pending[:], bodies[:]))
            pending = []
        buf, bodies = [], []

    while i < n:
        c = sql[i]
        if c == "\n":
            line += 1
        if sql.startswith("--", i):
            j = sql.find("\n", i)
            j = n if j < 0 else j
            comment = sql[i + 2:j].strip()
            all_comments.append((line, comment))
            pending.append(comment)
            i = j
            continue
        if sql.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if sql.startswith("/*", j):
                    depth += 1; j += 2
                elif sql.startswith("*/", j):
                    depth -= 1; j += 2
                else:
                    j += 1
            line += sql.count("\n", i, j)
            i = j
            continue
        if c == "'":
            j = i + 1
            while j < n:
                if sql[j] == "'" and sql[j + 1:j + 2] == "'":
                    j += 2
                elif sql[j] == "\\" and i > 0 and sql[i - 1] in "eE":
                    j += 2
                elif sql[j] == "'":
                    break
                else:
                    j += 1
            line += sql.count("\n", i, j)
            if not buf or not "".join(buf).strip():
                stmt_line = line
            buf.append("'x'")
            i = j + 1
            continue
        if c == '"':
            j = sql.find('"', i + 1)
            j = n - 1 if j < 0 else j
            buf.append(sql[i:j + 1])
            i = j + 1
            continue
        if c == "$":
            m = re.match(r"\$([A-Za-z_][A-Za-z0-9_]*)?\$", sql[i:])
            if m:
                tag = m.group(0)
                j = sql.find(tag, i + len(tag))
                j = n if j < 0 else j
                bodies.append(sql[i + len(tag):j])
                buf.append("$$")
                line += sql.count("\n", i, j)
                i = j + len(tag)
                continue
        if c == ";":
            flush()
            i += 1
            continue
        if not c.isspace() and not "".join(buf).strip():
            stmt_line = line
        buf.append(c)
        i += 1
    flush()
    return stmts, all_comments


def split_top(s: str) -> list[str]:
    """괄호 깊이 0의 쉼표로 ALTER TABLE 하위 동작을 나눈다."""
    out, depth, cur = [], 0, []
    for ch in s:
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        if ch == "," and depth == 0:
            out.append("".join(cur).strip()); cur = []
        else:
            cur.append(ch)
    if "".join(cur).strip():
        out.append("".join(cur).strip())
    return out


IDENT = r'(?:"[^"]+"|[A-Za-z_][A-Za-z0-9_$.]*)'
# DO 블록 본문 문장 앞에 붙는 plpgsql 제어 키워드(BEGIN, IF ... THEN, ELSE, LOOP)
PLPGSQL_PREFIX = re.compile(r"^(?:(?:BEGIN|ELSE|LOOP)\s+|(?:IF|ELSIF|WHILE|FOR)\b.*?\b(?:THEN|LOOP)\s+)+", re.I)


def norm(name: str) -> str:
    return name.strip('"').lower().split(".")[-1]


@dataclass
class Ctx:
    new_tables: set
    validated_not_null: set = field(default_factory=set)     # (표, 열): NOT VALID 추가됨
    not_valid_constraints: dict = field(default_factory=dict)  # 제약 이름 -> 표
    has_not_valid: bool = False
    txn: bool = True
    concurrency_ok: bool = False


def analyze_stmt(st: Stmt, ctx: Ctx, emit) -> None:
    t = st.text
    up = t.upper()

    m = re.match(rf"CREATE TABLE (?:IF NOT EXISTS )?({IDENT})", t, re.I)
    if m:
        ctx.new_tables.add(norm(m.group(1)))
        return

    if up.startswith("DO "):
        for body in st.bodies:
            inner, _ = split_statements(body)
            for s2 in inner:
                s2.text = PLPGSQL_PREFIX.sub("", s2.text)
                s2.line = st.line
                s2.comments = st.comments
                analyze_stmt(s2, ctx, emit)
        return

    m = re.match(rf"CREATE (UNIQUE )?INDEX (CONCURRENTLY )?(?:IF NOT EXISTS )?(?:{IDENT} )?ON (?:ONLY )?({IDENT})", t, re.I)
    if m:
        tbl = norm(m.group(3))
        if m.group(2):
            if not ctx.concurrency_ok:
                emit("concurrency-config", st, "CREATE INDEX CONCURRENTLY는 Flyway 기본 설정(트랜잭션 advisory lock)에서 자기 자신의 "
                     "트랜잭션을 기다리며 멈춘다. 모듈 application.yml에 `spring.flyway.postgresql.transactional-lock: false`를 둔다")
        elif tbl not in ctx.new_tables:
            emit("create-index", st, f"{tbl}에 CONCURRENTLY 없는 CREATE INDEX는 빌드 동안 쓰기를 막고, 앞선 ALTER가 있으면 읽기도 막는다. "
                 "CREATE INDEX CONCURRENTLY(+ .sql.conf executeInTransaction=false)를 쓴다")
        return

    m = re.match(rf"(UPDATE|DELETE FROM) (?:ONLY )?({IDENT})", t, re.I)
    if m:
        tbl = norm(m.group(2))
        if tbl not in ctx.new_tables and tbl != "flyway_schema_history":
            emit("bulk-dml", st, f"{tbl}의 UPDATE/DELETE는 행 잠금을 커밋까지 쥐고, 같은 파일의 앞선 ALTER TABLE이 쥔 "
                 "ACCESS EXCLUSIVE를 갱신 시간만큼 연장한다. 배치로 나눠 별도 단계에서 실행한다")
        return

    m = re.match(rf"ALTER TABLE (?:IF EXISTS )?(?:ONLY )?({IDENT}) (.*)$", t, re.I)
    if not m:
        return
    tbl, rest = norm(m.group(1)), m.group(2)
    if tbl in ctx.new_tables:
        return
    for action in split_top(rest):
        a = action
        au = a.upper()
        cm = re.match(rf"ADD (?:CONSTRAINT ({IDENT}) )?(CHECK|FOREIGN KEY|UNIQUE|PRIMARY KEY|NOT NULL|EXCLUDE)\b(.*)$", a, re.I)
        if cm:
            cname, kind, tail = cm.group(1), cm.group(2).upper(), cm.group(3)
            nv = bool(re.search(r"\bNOT VALID\b", tail, re.I))
            if kind in ("CHECK", "FOREIGN KEY", "NOT NULL"):
                if nv:
                    ctx.has_not_valid = True
                    if cname:
                        ctx.not_valid_constraints[norm(cname)] = tbl
                    nn = re.match(r"\(\s*(\S+?)\s+IS NOT NULL\s*\)", tail.strip(), re.I) if kind == "CHECK" else None
                    if nn:
                        ctx.validated_not_null.add((tbl, norm(nn.group(1))))
                    if kind == "NOT NULL":
                        ctx.validated_not_null.add((tbl, norm(re.sub(r"\bNOT VALID\b", "", tail, flags=re.I).strip().split()[0])))
                else:
                    emit("add-constraint", st, f"{tbl}에 NOT VALID 없는 ADD {kind}는 ACCESS EXCLUSIVE 아래 전체 scan을 한다. "
                         "`NOT VALID`로 추가하고 다음 마이그레이션에서 `VALIDATE CONSTRAINT`를 실행한다")
            elif kind in ("UNIQUE", "PRIMARY KEY"):
                if not re.search(r"\bUSING INDEX\b", tail, re.I):
                    emit("add-unique", st, f"{tbl}의 ADD {kind}는 ACCESS EXCLUSIVE 아래 인덱스를 만든다. CREATE UNIQUE INDEX "
                         "CONCURRENTLY 뒤 `ADD CONSTRAINT ... USING INDEX`를 쓴다")
            continue
        vm = re.match(rf"VALIDATE CONSTRAINT ({IDENT})", a, re.I)
        if vm:
            if norm(vm.group(1)) in ctx.not_valid_constraints and ctx.txn:
                emit("validate-same-tx", st, "NOT VALID와 VALIDATE CONSTRAINT가 같은 트랜잭션(한 Flyway 파일)이다. 앞선 ALTER의 "
                     "ACCESS EXCLUSIVE가 커밋까지 남아 scan이 잠금 안에서 돈다. VALIDATE를 다음 마이그레이션으로 옮긴다")
            continue
        if re.match(r"ADD (?:COLUMN )?(?:IF NOT EXISTS )?", a, re.I) and not re.match(r"ADD (CONSTRAINT|CHECK|FOREIGN|UNIQUE|PRIMARY|EXCLUDE)\b", a, re.I):
            colm = re.match(rf"ADD (?:COLUMN )?(?:IF NOT EXISTS )?({IDENT}) (.*)$", a, re.I)
            if colm:
                body = colm.group(2)
                if re.search(r"\bGENERATED ALWAYS AS\b.*\bSTORED\b", body, re.I):
                    emit("add-column-rewrite", st, f"{tbl}.{norm(colm.group(1))} GENERATED STORED는 표 전체를 재작성한다(ACCESS EXCLUSIVE). "
                         "빈 열을 추가하고 배치로 채운 뒤 trigger나 앱으로 유지한다")
                dm = re.search(r"\bDEFAULT\b(.*)$", body, re.I)
                if dm and VOLATILE_DEFAULT.search(dm.group(1)):
                    emit("add-column-rewrite", st, f"{tbl}.{norm(colm.group(1))}의 휘발성 DEFAULT는 표 전체를 재작성한다. NULL 열 추가 뒤 배치로 채운다")
                if re.search(r"\bREFERENCES\b", body, re.I):
                    emit("add-constraint", st, f"{tbl}.{norm(colm.group(1))}의 REFERENCES 열 추가는 FK 검증을 같은 잠금 안에서 한다. "
                         "열 추가 뒤 `ADD CONSTRAINT ... FOREIGN KEY ... NOT VALID`를 쓴다")
            continue
        tm = re.match(rf"ALTER (?:COLUMN )?({IDENT}) (?:SET DATA )?TYPE\b", a, re.I)
        if tm:
            emit("alter-column-type", st, f"{tbl}.{norm(tm.group(1))} 타입 변경은 재작성 또는 scan이다(binary 호환이면 허용 주석에 근거를 적는다). "
                 "새 열 추가, 이중 쓰기, 전환 순서를 쓴다")
            continue
        nm = re.match(rf"ALTER (?:COLUMN )?({IDENT}) SET NOT NULL\b", a, re.I)
        if nm:
            col = norm(nm.group(1))
            if (tbl, col) not in ctx.validated_not_null:
                emit("set-not-null", st, f"{tbl}.{col} SET NOT NULL은 ACCESS EXCLUSIVE 아래 전체 scan이다. 먼저 "
                     f"`ADD CONSTRAINT ... CHECK ({col} IS NOT NULL) NOT VALID` + `VALIDATE CONSTRAINT`(별도 마이그레이션)를 두면 scan을 건너뛴다")
            continue


def collect_new_tables(stmts: list[Stmt]) -> set:
    out = set()
    for s in stmts:
        m = re.match(rf"CREATE TABLE (?:IF NOT EXISTS )?({IDENT})", s.text, re.I)
        if m:
            out.add(norm(m.group(1)))
    return out


def allowed(rule: str, st: Stmt, file_allow: dict) -> bool:
    if rule in file_allow:
        return True
    for c in st.comments:
        m = ALLOW_RE.search(c)
        if m and m.group(1) == "allow" and rule in [r.strip() for r in m.group(2).split(",")]:
            return True
    return False


CONCURRENT_STMT = re.compile(r"\bCONCURRENTLY\b", re.I)


def lint_sql(path: str, sql: str, extra_new_tables: set | None = None, concurrency_ok: bool = False) -> list[Finding]:
    stmts, comments = split_statements(sql)
    findings: list[Finding] = []
    file_allow: dict = {}
    for ln, c in comments:
        m = ALLOW_RE.search(c)
        if m and m.group(1) == "allow-file":
            for r in m.group(2).split(","):
                file_allow[r.strip()] = ln
    # 사유 없는 허용 주석은 무효로 보고 위반으로 알린다
    for ln, c in comments:
        if "migration-lint:" in c and not ALLOW_RE.search(c):
            findings.append(Finding(path, ln, "allow-syntax", "허용 주석 형식: `-- migration-lint: allow <규칙> -- <사유>` (사유 필수)"))
    concurrent = [st for st in stmts if CONCURRENT_STMT.search(st.text) and not st.text.upper().startswith("DO ")]
    # CONCURRENTLY가 있는 파일은 Flyway가 트랜잭션 밖에서 실행한다(.sql.conf 불필요, EXP-188 H11)
    ctx = Ctx(new_tables=set(extra_new_tables or ()), txn=not concurrent, concurrency_ok=concurrency_ok)

    def emit(rule, st, msg):
        if not allowed(rule, st, file_allow):
            findings.append(Finding(path, st.line, rule, msg))

    for st in stmts:
        if concurrent and st not in concurrent:
            emit("mixed-concurrently", st, "CONCURRENTLY 문장과 같은 파일의 다른 문장은 Flyway가 거부한다(transactional과 "
                 "non-transactional 혼합). CONCURRENTLY 문장만 따로 마이그레이션 파일로 나눈다")
            break
    for st in stmts:
        analyze_stmt(st, ctx, emit)
    locked = []   # 기존 표를 처음 ALTER 하는 문장 순서
    for st in stmts:
        m = re.match(rf"ALTER TABLE (?:IF EXISTS )?(?:ONLY )?({IDENT}) ", st.text, re.I)
        if m and norm(m.group(1)) not in ctx.new_tables and norm(m.group(1)) not in [t for t, _ in locked]:
            locked.append((norm(m.group(1)), st))
    if len(locked) >= 2:
        names = ", ".join(t for t, _ in locked)
        emit("multi-table-lock", locked[1][1], f"한 파일이 기존 표 {len(locked)}개({names})를 ALTER 한다. 첫 표의 ACCESS EXCLUSIVE를 쥔 채 "
             "둘째 표를 기다리므로, 앱이 두 표를 반대 순서로 쓰면 교착한다(V10 실측 29/29). 표마다 마이그레이션을 나눈다")
    return findings


def parse_name(path: str):
    m = MIGRATION_RE.match(path)
    return (m.group("dir"), int(m.group("ver")), m.group("name")) if m else None


def read(path: str) -> str:
    with open(path, encoding="utf8") as f:
        return f.read()


def concurrency_configured(text: str | None) -> bool:
    """모듈 application.yml의 postgresql: 블록에 transactional-lock: false가 있는지."""
    if not text:
        return False
    m = re.search(r"^([ \t]*)postgresql:[ \t]*\n((?:\1[ \t]+.*(?:\n|$))+)", text, re.M)
    return bool(m and re.search(r"^[ \t]*transactional-lock:[ \t]*false\b", m.group(2), re.M))


def module_config(repo: str, ref: str | None, migration_path: str) -> str | None:
    cfg = migration_path.split("/db/migration/")[0] + "/application.yml"
    try:
        return git(repo, "show", f"{ref}:{cfg}") if ref else read(os.path.join(repo, cfg))
    except (subprocess.CalledProcessError, OSError):
        return None


def git(repo: str, *args: str) -> str:
    return subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True, check=True).stdout


def is_module_case_rename(repo: str, base: str, head: str, old: str, new: str) -> bool:
    """모듈 디렉터리 대소문자만 바뀐 pure rename은 checksum 변경이 아니다.

    Flyway는 classpath의 db/migration 아래 논리 경로와 파일 내용(checksum)을 본다.
    `atlas-application/.../db/migration/V1__x.sql` -> `Atlas-application/.../db/migration/V1__x.sql`
    처럼 모듈 디렉터리만 case 변경되고 상대 경로·blob이 같으면 기존 마이그레이션 수정이 아니다.
    """
    if not (MIGRATION_RE.match(old) and MIGRATION_RE.match(new)):
        return False
    old_tail = old.split("/db/migration/", 1)
    new_tail = new.split("/db/migration/", 1)
    if len(old_tail) != 2 or len(new_tail) != 2 or old_tail[1] != new_tail[1]:
        return False
    if old_tail[0].lower() != new_tail[0].lower():
        return False
    return git(repo, "rev-parse", f"{base}:{old}") == git(repo, "rev-parse", f"{head}:{new}")


def all_migrations(repo: str, ref: str | None = None) -> list[str]:
    if ref:
        names = git(repo, "ls-tree", "-r", "--name-only", ref).splitlines()
    else:
        names = [os.path.relpath(os.path.join(d, f), repo) for d, _, fs in os.walk(repo) for f in fs]
    return sorted(n for n in names if MIGRATION_RE.match(n) and "/build/" not in n and "/bin/" not in n
                  and "/src/test/" not in n)


def lint_versions(files: list[str], base_files: list[str], added: list[str]) -> list[Finding]:
    out: list[Finding] = []
    seen: dict = {}
    for f in files:
        d, v, _ = parse_name(f)
        seen.setdefault((d, v), []).append(f)
    for (d, v), fs in seen.items():
        if len(fs) > 1:
            out.append(Finding(fs[-1], 1, "version-duplicate", f"같은 번호 V{v}: {', '.join(os.path.basename(x) for x in fs)}"))
    base_max: dict = {}
    for f in base_files:
        d, v, _ = parse_name(f)
        base_max[d] = max(base_max.get(d, 0), v)
    for f in added:
        d, v, _ = parse_name(f)
        if v <= base_max.get(d, 0):
            out.append(Finding(f, 1, "version-order", f"V{v}은 기준 브랜치의 최대 번호 V{base_max[d]} 이하다. "
                               "Flyway는 이미 적용된 더 높은 번호 아래의 새 번호를 거부한다(outOfOrder=false). 다음 번호로 올린다"))
    return out


def open_pr_collisions(repo: str, added: list[str], self_pr: str | None) -> list[Finding]:
    try:
        raw = subprocess.run(["gh", "pr", "list", "--state", "open", "--limit", "100", "--json", "number,title,files"],
                             capture_output=True, text=True, check=True, cwd=repo).stdout
    except (OSError, subprocess.CalledProcessError) as e:
        print(f"경고: 열린 PR 조회 실패, version-collision 검사를 건너뜀 ({type(e).__name__})", file=sys.stderr)
        return []
    mine = {}
    for f in added:
        d, v, _ = parse_name(f)
        mine[(d, v)] = f
    out = []
    for pr in json.loads(raw):
        if self_pr and str(pr["number"]) == str(self_pr):
            continue
        for fi in pr.get("files", []):
            p = parse_name(fi["path"])
            if p and (p[0], p[1]) in mine and fi["path"] != mine[(p[0], p[1])]:
                out.append(Finding(mine[(p[0], p[1])], 1, "version-collision",
                                   f"PR #{pr['number']}도 V{p[1]}을 추가한다({os.path.basename(fi['path'])}). 먼저 병합되는 쪽이 번호를 갖고 "
                                   "나머지는 다음 번호로 올린다"))
    return out


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--repo", default=".")
    ap.add_argument("--base", default="origin/main")
    ap.add_argument("--head", default="HEAD")
    ap.add_argument("--audit", action="store_true", help="모든 마이그레이션을 검사하고 종료코드 0")
    ap.add_argument("--open-prs", action="store_true")
    ap.add_argument("--self-pr", default=os.environ.get("PR_NUMBER"))
    ap.add_argument("--json", action="store_true")
    a = ap.parse_args(argv)
    repo = os.path.abspath(a.repo)

    findings: list[Finding] = []
    if a.audit:
        files = all_migrations(repo)
        for f in files:
            ok = concurrency_configured(module_config(repo, None, f))
            findings += lint_sql(f, read(os.path.join(repo, f)), concurrency_ok=ok)
        findings += lint_versions(files, [], [])
    else:
        head_files = all_migrations(repo, a.head)
        base_files = all_migrations(repo, a.base)
        diff = git(repo, "diff", "--name-status", "-M", a.base, a.head).splitlines()
        added = []
        for line in diff:
            parts = line.split("\t")
            status, paths = parts[0], parts[1:]
            if status.startswith("R") and len(paths) == 2 and is_module_case_rename(
                    repo, a.base, a.head, paths[0], paths[1]):
                continue
            for p in paths:
                if not MIGRATION_RE.match(p) or "/src/test/" in p:
                    continue
                if status.startswith("A"):
                    added.append(p)
                elif p in base_files:
                    findings.append(Finding(p, 1, "immutable-migration",
                                            "병합된 마이그레이션을 수정·삭제·이름 변경하면 적용된 DB의 checksum 검증이 실패한다. 새 번호로 고친다"))
        findings += lint_versions(head_files, base_files, added)
        new_tables: set = set()
        for p in added:
            sql = git(repo, "show", f"{a.head}:{p}")
            new_tables |= collect_new_tables(split_statements(sql)[0])
        for p in added:
            sql = git(repo, "show", f"{a.head}:{p}")
            ok = concurrency_configured(module_config(repo, a.head, p))
            findings += lint_sql(p, sql, extra_new_tables=new_tables, concurrency_ok=ok)
        if a.open_prs:
            findings += open_pr_collisions(repo, added, a.self_pr)

    if a.json:
        print(json.dumps([f.__dict__ for f in findings], ensure_ascii=False, indent=1))
    else:
        for f in findings:
            print(f.text())
        by_rule: dict = {}
        for f in findings:
            by_rule[f.rule] = by_rule.get(f.rule, 0) + 1
        files_hit = len({f.file for f in findings})
        print(f"migration-lint: 지적 {len(findings)}건, 파일 {files_hit}개 {dict(sorted(by_rule.items()))}")
    return 0 if (a.audit or not findings) else 1


if __name__ == "__main__":
    sys.exit(main())
