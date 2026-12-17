#!/usr/bin/env python3
"""모듈 결합 계측(EXP-183). 표준 라이브러리만 사용한다.

하위 명령
  imports            모듈 쌍별 import 수, 클래스 수, fan-in/out
  tx-static          다른 모듈 타입을 호출하는 transaction 영역(@Transactional, TransactionTemplate)
  sql                타 모듈 table을 건드리는 SQL literal 지점(읽기/쓰기)
  fk                 migration을 적용한 DB의 cross-owner FK (--container 필요)
  trace              PostgreSQL 로그의 transaction별 쓰기 table 집합 (--log 필요)
  cadence            최근 N일 모듈별 commit 수와 독립 변경 비율

모든 출력은 Markdown 표다. DB 접근은 docker exec psql만 사용하고 호스트에 아무것도 설치하지 않는다.
"""
import argparse
import collections
import fnmatch
import os
import re
import statistics
import subprocess
import sys

ROOT = subprocess.run(['git', 'rev-parse', '--show-toplevel'], capture_output=True, text=True,
                      cwd=os.path.dirname(os.path.abspath(__file__))).stdout.strip()
# 디렉터리 -> 패키지 루트(com.atlas.<pkg>). inventory-location만 하이픈이 빠진다.
MODULES = {
    'account': 'account', 'ad': 'ad', 'admission': 'admission', 'ai': 'ai', 'application': 'application',
    'catalog': 'catalog', 'inventory': 'inventory', 'inventory-location': 'inventorylocation',
    'order': 'order', 'payment': 'payment', 'settlement': 'settlement',
}
PKG_TO_MODULE = {v: k for k, v in MODULES.items()}
DOMAIN = [m for m in MODULES if m != 'application']

# 후보 경계(EXP-183 사전 등록). table token은 manifest와 같은 exact 또는 끝 * prefix다. K0는 별도 DB라 이 표에 없다.
CANDIDATES = {
    'K1 settlement': ['settlement_*', 'seller_payout_profile', 'seller_payout_profile_action', 'paypal_balance_report_*'],
    'K2 notification+audit': ['account_notification_outbox', 'domain_audit_event'],
    'K3 catalog search': ['product', 'product_category', 'product_category_assignment', 'product_channel_availability',
                          'product_listing_projection', 'seller_sku'],
    'K4 admission': ['admission_counter', 'admission_ticket', 'campaign'],
    'K5 refund/return': ['order_refund_request', 'order_refund_request_item', 'order_refund_summary', 'order_return',
                         'order_return_item', 'order_inventory_restock', 'order_inventory_restock_item'],
    'K6 payment': ['payment_*', 'paypal_webhook_retry*'],
}


def in_candidate(table, tokens):
    return any(table == t or (t.endswith('*') and table.startswith(t[:-1])) for t in tokens)


def java_sources(module):
    base = os.path.join(ROOT, f'Atlas-{module}', 'src', 'main', 'java')
    for dirpath, _, files in os.walk(base):
        for name in sorted(files):
            if name.endswith('.java'):
                yield os.path.join(dirpath, name)


def read(path):
    with open(path, encoding='utf-8') as handle:
        return handle.read()


def md_table(header, rows):
    out = ['| ' + ' | '.join(header) + ' |', '|' + '|'.join('---' for _ in header) + '|']
    for row in rows:
        out.append('| ' + ' | '.join(str(c) for c in row) + ' |')
    return '\n'.join(out)


IMPORT = re.compile(r'^import\s+(?:static\s+)?com\.atlas\.([a-z]+)\.([\w.]+);', re.M)


def cmd_imports(_):
    # (from, to) -> imports, 소스 클래스 집합, 대상 클래스 집합
    imports = collections.Counter()
    src_classes = collections.defaultdict(set)
    dst_classes = collections.defaultdict(set)
    files = collections.Counter()
    for module in MODULES:
        for path in java_sources(module):
            files[module] += 1
            for pkg, rest in IMPORT.findall(read(path)):
                target = PKG_TO_MODULE.get(pkg)
                if target is None or target == module:
                    continue
                imports[(module, target)] += 1
                src_classes[(module, target)].add(path)
                dst_classes[(module, target)].add(pkg + '.' + rest)
    rows = []
    for (a, b), count in sorted(imports.items(), key=lambda kv: (-kv[1], kv[0])):
        rows.append((a, b, count, len(src_classes[(a, b)]), len(dst_classes[(a, b)])))
    print('### 모듈 쌍별 import (소스 main, 같은 모듈 제외)\n')
    print(md_table(['from', 'to', 'import 수', '호출 클래스 수', '대상 타입 수'], rows))
    fan_out = collections.defaultdict(set)
    fan_in = collections.defaultdict(set)
    for (a, b) in imports:
        fan_out[a].add(b)
        fan_in[b].add(a)
    print('\n### 모듈별 fan-in/out\n')
    out_rows = []
    for module in MODULES:
        out_total = sum(c for (a, _), c in imports.items() if a == module)
        in_total = sum(c for (_, b), c in imports.items() if b == module)
        out_rows.append((module, files[module], len(fan_out[module]), out_total, len(fan_in[module]), in_total))
    print(md_table(['module', 'main 파일 수', 'fan-out 모듈', 'out import', 'fan-in 모듈', 'in import'], out_rows))
    domain_cycles = [(a, b) for (a, b) in imports if (b, a) in imports and a < b and 'application' not in (a, b)]
    print(f'\n- 도메인 모듈 사이 양방향 import 쌍: {len(domain_cycles)} {domain_cycles}')


FIELD = re.compile(r'(?:private|protected|public)?\s*(?:final\s+)?([A-Z]\w*(?:<[^;=]*>)?)\s+(\w+)\s*;')
CTOR_PARAM = re.compile(r'([A-Z]\w*)\s+(\w+)\s*[,)]')
TX_ANN = re.compile(r'@Transactional\b')
CONTROL = {'if', 'for', 'while', 'catch', 'switch', 'synchronized', 'try', 'else', 'return'}
TEMPLATE_CALL = re.compile(r'\b(\w+)\.(execute|executeWithoutResult)\s*\(')


def balanced(text, start, open_ch, close_ch):
    """start 위치의 open_ch에서 짝이 맞는 close_ch까지의 구간(문자열 리터럴 단순 처리)."""
    depth = 0
    i = start
    in_str = False
    while i < len(text):
        ch = text[i]
        if in_str:
            if ch == '\\':
                i += 1
            elif ch == '"':
                in_str = False
        elif ch == '"':
            in_str = True
        elif ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return start, i
        i += 1
    return start, len(text) - 1


def type_modules(text):
    """파일이 import한 단순 타입 이름 -> 모듈."""
    result = {}
    for pkg, rest in IMPORT.findall(text):
        module = PKG_TO_MODULE.get(pkg)
        if module:
            result[rest.split('.')[-1]] = module
    return result


def cmd_tx_static(_):
    rows = []
    regions = collections.Counter()
    foreign_regions = collections.Counter()
    for module in MODULES:
        for path in java_sources(module):
            text = read(path)
            if '@Transactional' not in text and 'TransactionTemplate' not in text:
                continue
            tmap = type_modules(text)
            fields = {}
            for m in FIELD.finditer(text):
                fields[m.group(2)] = re.sub(r'<.*', '', m.group(1))
            for m in CTOR_PARAM.finditer(text):
                fields.setdefault(m.group(2), m.group(1))
            foreign_fields = {n: t for n, t in fields.items() if tmap.get(t) not in (None, module)}
            template_names = {n for n, t in fields.items() if t == 'TransactionTemplate'}
            spans = []
            for m in TX_ANN.finditer(text):
                brace = text.find('{', m.end())
                semi = text.find(';', m.end())
                if brace == -1 or (semi != -1 and semi < brace):
                    continue
                paren = text.find('(', m.end())
                name_match = re.search(r'(\w+)\s*\(', text[m.end():brace])
                name = name_match.group(1) if name_match else '?'
                s, e = balanced(text, brace, '{', '}')
                spans.append((name, text[s:e]))
            for m in TEMPLATE_CALL.finditer(text):
                if m.group(1) not in template_names:
                    continue
                s, e = balanced(text, m.end() - 1, '(', ')')
                names = [n for n in re.findall(r'\b(\w+)\s*\([^)]*\)\s*(?:throws [\w, ]+)?\s*\{', text[:m.start()])
                         if n not in CONTROL]
                spans.append((names[-1] if names else '?', text[s:e]))
            for name, body in spans:
                regions[module] += 1
                touched = collections.defaultdict(set)
                for field, ftype in foreign_fields.items():
                    for call in re.findall(r'\b' + re.escape(field) + r'\.(\w+)\s*\(', body):
                        touched[tmap[ftype]].add(f'{ftype}.{call}')
                if touched:
                    foreign_regions[module] += 1
                    cls = os.path.basename(path)[:-5]
                    rows.append((module, f'{cls}.{name}', ', '.join(sorted(touched)),
                                 '; '.join(sorted(x for v in touched.values() for x in v))[:150]))
    print('### transaction 영역과 타 모듈 호출 (정적, 필드 타입 추적)\n')
    summary = [(m, regions[m], foreign_regions[m]) for m in MODULES]
    print(md_table(['module', 'transaction 영역 수', '타 모듈 호출 포함 영역 수'], summary))
    callee_regions = collections.defaultdict(set)
    for module, where, called, _ in rows:
        for target in called.split(', '):
            callee_regions[target].add(f'{module}:{where}')
    print('\n#### 호출된 모듈별: 다른 모듈의 transaction 영역 안에서 호출된 영역 수\n')
    print(md_table(['호출된 모듈', '호출한 transaction 영역 수', '호출 영역의 클래스'],
                   [(t, len(v), ', '.join(sorted({w.split('.')[0] for w in v}))[:160])
                    for t, v in sorted(callee_regions.items(), key=lambda kv: -len(kv[1]))]))
    print('\n#### 타 모듈 호출을 포함한 영역\n')
    print(md_table(['module', '클래스.메서드', '호출한 모듈', '호출'], sorted(rows)))


SQL_TEXT = re.compile(r'(?s)"""(.*?)"""|"((?:[^"\\]|\\.)*)"')
TABLE_REF = re.compile(r'(?i)\b(INSERT\s+INTO|FROM|JOIN|UPDATE|DELETE\s+FROM|TRUNCATE(?:\s+TABLE)?)\s+([a-z_][a-z0-9_]*)')
SQL_STATEMENT = re.compile(r'(?i)\b(SELECT|INSERT|UPDATE|DELETE|TRUNCATE)\b')
CREATE_TABLE = re.compile(r'CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([a-z_][a-z0-9_]*)', re.I)


def load_manifest():
    rules = []
    with open(os.path.join(ROOT, 'config', 'module-table-ownership.txt'), encoding='utf-8') as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith('#'):
                continue
            scope, owner, token = line.split()
            rules.append((scope, owner, token))
    return rules


def owner_of(table, scope, rules):
    exact = [o for s, o, t in rules if s == scope and not t.endswith('*') and t == table]
    if exact:
        return exact[0]
    prefix = [o for s, o, t in rules if s == scope and t.endswith('*') and table.startswith(t[:-1])]
    return prefix[0] if prefix else None


def sql_literals(text):
    for m in SQL_TEXT.finditer(text):
        yield m.group(1) or m.group(2) or ''


def migration_files(scope):
    d = os.path.join(ROOT, 'Atlas-application', 'src', 'main', 'resources', 'db', 'migration') if scope == 'app' \
        else os.path.join(ROOT, 'Atlas-inventory-location', 'src', 'main', 'resources', 'db', 'migration')
    def key(name):
        m = re.match(r'V(\d+)__', name)
        return int(m.group(1)) if m else 0
    return [os.path.join(d, f) for f in sorted(os.listdir(d), key=key) if f.endswith('.sql')]


def cmd_sql(_):
    rules = load_manifest()
    tables = set()
    for path in migration_files('app'):
        tables |= set(CREATE_TABLE.findall(read(path)))
    rows = []
    reads = collections.Counter()
    writes = collections.Counter()
    for module in MODULES:
        scope = 'location' if module == 'inventory-location' else 'app'
        for path in java_sources(module):
            seen = set()
            for sql in sql_literals(read(path)):
                if not SQL_STATEMENT.search(sql):
                    continue
                for verb, table in TABLE_REF.findall(sql):
                    if scope == 'app' and table not in tables:
                        continue
                    owner = owner_of(table, scope, rules)
                    if owner in (None, module, 'platform', 'legacy'):
                        continue
                    write = bool(re.match(r'(?i)(INSERT|UPDATE|DELETE|TRUNCATE)', verb))
                    key = (module, owner, table, write, os.path.basename(path))
                    if key in seen:
                        continue
                    seen.add(key)
                    (writes if write else reads)[(module, owner)] += 1
                    rows.append(key)
    print('### 타 모듈 소유 table에 접근하는 SQL 지점 (클래스당 table·읽기/쓰기 1회 계수)\n')
    pair_rows = []
    for (module, owner) in sorted(set(reads) | set(writes)):
        pair_rows.append((module, owner, reads[(module, owner)], writes[(module, owner)]))
    print(md_table(['접근 모듈', 'table owner', '읽기 지점', '쓰기 지점'], pair_rows))
    print('\n#### 접근 지점 상세(읽기/쓰기)\n')
    print(md_table(['접근 모듈', 'owner', 'table', '읽기/쓰기', '클래스 파일'],
                   sorted((m, o, t, '쓰기' if w else '읽기', f) for (m, o, t, w, f) in rows)))
    print('\n#### 후보 경계별 타 모듈 SQL 접근 (m1.3)\n')
    crows = []
    for name, tokens in CANDIDATES.items():
        r = sorted({(m, t, f) for (m, o, t, w, f) in rows if not w and in_candidate(t, tokens)})
        w = sorted({(m, t, f) for (m, o, t, w2, f) in rows if w2 and in_candidate(t, tokens)})
        crows.append((name, len(w), len(r), '; '.join(f'{t}@{f[:-5]}' for _, t, f in w + r)[:200]))
    print(md_table(['후보', '쓰기 지점', '읽기 지점', 'table@클래스'], crows))


def psql(container, database, query, user='atlas'):
    result = subprocess.run(['docker', 'exec', '-i', container, 'psql', '-X', '-At', '-F', '\t', '-U', user,
                             '-d', database, '-c', query], capture_output=True, text=True)
    if result.returncode != 0:
        sys.exit(result.stderr)
    return [line.split('\t') for line in result.stdout.strip().split('\n') if line]


def cmd_fk(args):
    rules = load_manifest()
    fks = psql(args.container, args.database,
               "SELECT conrelid::regclass::text, confrelid::regclass::text, conname FROM pg_constraint WHERE contype='f' "
               "AND connamespace='public'::regnamespace ORDER BY 1,2")
    tables = psql(args.container, args.database,
                  "SELECT table_name FROM information_schema.tables WHERE table_schema='public' AND table_type='BASE TABLE'")
    print(f'### 스키마 사실\n\n- public base table {len(tables)}개, FK {len(fks)}개\n')
    unowned = [t[0] for t in tables if owner_of(t[0], 'app', rules) is None and not t[0].startswith('flyway')]
    print(f'- owner 미지정 table: {unowned}\n')
    rows = []
    for child, parent, name in fks:
        a = owner_of(child, 'app', rules)
        b = owner_of(parent, 'app', rules)
        rows.append((child, a, parent, b, 'CROSS' if a != b and None not in (a, b) else 'same'))
    cross = [r for r in rows if r[4] == 'CROSS']
    print(md_table(['child table', 'child owner', 'parent table', 'parent owner', '구분'], cross) if cross else '- cross-owner FK 0건')
    owners = collections.Counter(owner_of(t[0], 'app', rules) for t in tables)
    print('\n### owner별 table 수\n')
    print(md_table(['owner', 'table 수'], sorted(owners.items(), key=lambda kv: str(kv[0]))))
    by_owner = collections.Counter(r[1] for r in rows if r[4] == 'same')
    print('\n### owner 내부 FK 수\n')
    print(md_table(['owner', 'FK 수'], sorted(by_owner.items(), key=lambda kv: str(kv[0]))))
    print('\n### 후보 경계별 cross-boundary FK (m1.1)\n')
    crows = []
    for name, tokens in CANDIDATES.items():
        inside = [t[0] for t in tables if in_candidate(t[0], tokens)]
        edges = [(c, p) for c, p, _ in fks if in_candidate(c, tokens) != in_candidate(p, tokens)]
        crows.append((name, len(inside), len(edges), '; '.join(f'{c}->{p}' for c, p in edges)[:220]))
    print(md_table(['후보', 'table 수', 'cross FK 수', 'FK(child->parent)'], crows))
    if args.dump_fk:
        print('\n### FK 전체 (owner 내부 포함)\n')
        print(md_table(['child', 'child owner', 'parent', 'parent owner', '구분'], rows))


# log_line_prefix '%m [%p] %x %v ' 로그. statement는 여러 줄이라 타임스탬프로 시작하는 줄이 새 항목이다.
LOG_HEAD = re.compile(r'^\d{4}-\d\d-\d\d \S+ \S+ \[(\d+)\] (\d+) (\S+) (LOG|DETAIL|STATEMENT|ERROR):\s+(.*)$')


def parse_log(path):
    entries = []
    current = None
    for line in open(path, encoding='utf-8', errors='replace'):
        m = LOG_HEAD.match(line.rstrip('\n'))
        if m:
            if current:
                entries.append(current)
            current = list(m.groups())
        elif current:
            current[4] += '\n' + line.rstrip('\n')
    if current:
        entries.append(current)
    return entries


def cmd_trace(args):
    rules = load_manifest()
    by_tx = collections.defaultdict(lambda: collections.Counter())
    for pid, xid, vxid, level, message in parse_log(args.log):
        if level != 'LOG' or not re.match(r'(?:execute [^:]*|statement): ', message):
            continue
        sql = message.split(': ', 1)[1]
        if not vxid or vxid == '/':
            continue
        for verb, table in TABLE_REF.findall(sql):
            if re.match(r'(?i)(INSERT|UPDATE|DELETE|TRUNCATE)', verb) and owner_of(table, 'app', rules):
                by_tx[(pid, vxid)][table] += 1
    shapes = collections.defaultdict(lambda: [0, collections.Counter()])
    for (_, _), counter in by_tx.items():
        tables = tuple(sorted(counter))
        shapes[tables][0] += 1
        for t, c in counter.items():
            shapes[tables][1][t] += c
    rows = []
    cross = 0
    for tables, (count, writes) in sorted(shapes.items(), key=lambda kv: -kv[1][0]):
        owners = sorted({owner_of(t, 'app', rules) or '?' for t in tables})
        flag = len(owners) > 1
        cross += flag
        rows.append((count, ', '.join(tables)[:130], '+'.join(owners), 'CROSS' if flag else ''))
    print(f'### transaction 쓰기 모양: 쓰기 transaction {sum(v[0] for v in shapes.values())}건, '
          f'서로 다른 모양 {len(shapes)}개, owner 2개 이상 모양 {cross}개\n')
    print(md_table(['건수', '쓰기 table 집합', 'owner 집합', '구분'], rows))
    print('\n### 후보 경계별 transaction (m1.2): 후보 table을 쓰는 transaction 중 후보 밖 table도 쓰는 모양\n')
    brows = []
    detail = []
    for name, tokens in CANDIDATES.items():
        inside_tx = cross_tx = 0
        cross_shapes = []
        for tables, (count, _) in shapes.items():
            ins = [t for t in tables if in_candidate(t, tokens)]
            if not ins:
                continue
            inside_tx += count
            if len(ins) != len(tables):
                cross_tx += count
                cross_shapes.append(tables)
        brows.append((name, inside_tx, cross_tx, len(cross_shapes)))
        detail.extend((name, shapes[tb][0], ', '.join(tb)) for tb in cross_shapes)
    print(md_table(['후보', '후보 table을 쓰는 transaction 수', '그중 후보 밖 table도 쓴 수', '그런 모양 수'], brows))
    print('\n#### 후보 경계를 가로지르는 transaction 모양\n')
    print(md_table(['후보', '건수', '쓰기 table 집합'], detail))
    total_by_table = collections.Counter()
    for _, (_, writes) in shapes.items():
        total_by_table.update(writes)
    print('\n### table별 쓰기 statement 수\n')
    print(md_table(['table', 'owner', '쓰기 statement'],
                   [(t, owner_of(t, 'app', rules), c) for t, c in total_by_table.most_common()]))


def git(*args):
    return subprocess.run(['git', '-C', ROOT, *args], capture_output=True, text=True).stdout


def cmd_cadence(args):
    ref = args.ref
    log = git('log', ref, f'--since={args.days}.days', '--no-merges', '--name-only', '--pretty=format:@@%h|%ad', '--date=short')
    commits = []
    for chunk in log.split('@@')[1:]:
        lines = chunk.strip().split('\n')
        sha, date = lines[0].split('|')
        commits.append((sha, date, [p for p in lines[1:] if p]))
    # 저장소 이력이 요청 기간보다 짧으면 실제 이력 길이로 주 수를 계산한다(비율은 같은 창 안의 값끼리만 비교).
    import datetime
    dates = [datetime.date.fromisoformat(d) for _, d, _ in commits]
    span_days = (max(dates) - min(dates)).days + 1 if dates else args.days
    weeks = min(args.days, span_days) / 7.0
    per_module = collections.defaultdict(list)
    for sha, date, paths in commits:
        touched = set()
        for p in paths:
            m = re.match(r'atlas-([a-z-]+)/src/main/', p)
            if m and m.group(1) in MODULES:
                touched.add(m.group(1))
        for mod in touched:
            per_module[mod].append((sha, touched))
    rows = []
    rates = {}
    for mod in MODULES:
        entries = per_module.get(mod, [])
        solo = sum(1 for _, touched in entries if touched - {mod} <= {'application'} or touched == {mod})
        strict = sum(1 for _, touched in entries if touched == {mod})
        rates[mod] = len(entries) / weeks
        rows.append((mod, len(entries), f'{len(entries)/weeks:.2f}', strict,
                     f'{100*strict/len(entries):.0f}%' if entries else '-',
                     f'{100*solo/len(entries):.0f}%' if entries else '-'))
    print(f'### 최근 {args.days}일 main 코드 commit (기준 {ref}, merge 제외, 전체 non-merge commit {len(commits)}건, 주 {weeks:.1f}, 이력 {span_days}일)\n')
    print(md_table(['module', 'commit 수', '주당', '단독 commit', '단독 비율(application 동반 불허)',
                    '단독 비율(application 동반 허용)'], rows))
    domain = [rates[m] for m in DOMAIN if m != 'inventory-location']
    print(f'\n- 도메인 모듈 주당 commit 중앙값(inventory-location 포함 전체 {len(DOMAIN)}개): '
          f'{statistics.median([rates[m] for m in DOMAIN]):.2f}')
    if args.candidates:
        print('\n### 후보 경계별 commit (경로 glob)\n')
        crows = []
        median = statistics.median([rates[m] for m in DOMAIN])
        for spec in args.candidates:
            name, globs = spec.split('=', 1)
            patterns = globs.split(',')
            hit = []
            for sha, date, paths in commits:
                matched = [p for p in paths if any(fnmatch.fnmatch(p, g) for g in patterns)]
                if not matched:
                    continue
                others = {re.match(r'atlas-([a-z-]+)/src/main/', p).group(1) for p in paths
                          if re.match(r'atlas-([a-z-]+)/src/main/java', p)} - {'application'}
                own = {re.match(r'atlas-([a-z-]+)/src/main/', p).group(1) for p in matched
                       if re.match(r'atlas-([a-z-]+)/src/main/', p)}
                hit.append((sha, bool(others - own)))
            n = len(hit)
            independent = sum(1 for _, foreign in hit if not foreign)
            crows.append((name, n, f'{n/weeks:.2f}', f'{(n/weeks)/median:.2f}' if median else '-',
                          f'{100*independent/n:.0f}%' if n else '-'))
        print(md_table(['후보', 'commit 수', '주당', '도메인 중앙값 대비 비', '독립 변경 비율'], crows))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest='cmd', required=True)
    sub.add_parser('imports').set_defaults(fn=cmd_imports)
    sub.add_parser('tx-static').set_defaults(fn=cmd_tx_static)
    sub.add_parser('sql').set_defaults(fn=cmd_sql)
    fk = sub.add_parser('fk')
    fk.add_argument('--container', required=True)
    fk.add_argument('--database', default='atlas')
    fk.add_argument('--dump-fk', action='store_true')
    fk.set_defaults(fn=cmd_fk)
    tr = sub.add_parser('trace')
    tr.add_argument('--log', required=True)
    tr.set_defaults(fn=cmd_trace)
    cd = sub.add_parser('cadence')
    cd.add_argument('--ref', default='origin/main')
    cd.add_argument('--days', type=int, default=90)
    cd.add_argument('--candidates', nargs='*', help='이름=glob,glob ...')
    cd.set_defaults(fn=cmd_cadence)
    args = parser.parse_args()
    args.fn(args)


if __name__ == '__main__':
    main()
