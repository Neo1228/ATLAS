// EXP-186 보조 관측(OBS_EXTRA=1): Grafana 로그 뷰(Loki)와 Jaeger trace waterfall 캡처.
// 앱 JVM 이 실제로 남긴 로그와 실제로 보낸 span 만 쓴다. 데이터가 없으면 캡처하지 않고 로그만 남기며,
// 이 모듈의 어떤 실패도 검증 결과(check)에 영향을 주지 않는다. 자격 증명·토큰·URL·PayPal 식별자는 가려서 올린다.
import { execFileSync } from 'node:child_process';
import { mkdirSync, readdirSync, readFileSync } from 'node:fs';
import { ROOT, PRIVATE, RESULTS_DIR, capture, log } from './stack.mjs';

const LOKI = process.env.LOKI_URL;
const JAEGER = process.env.JAEGER_URL;
const SERVICE = 'atlas-application';

/** 대시보드 패널 18 의 질의와 같다. 구간 안에 줄이 있을 때만 캡처한다. */
export const APP_LOGQL = '{job="atlas-app"} |~ "(?i)started atlas|recover|restock|refund|reservation|claim|lease|capture|WARN|ERROR"';

const mask = (line) => line.replace(/https?:\/\/\S+/g, '<url>').replace(/\b(?=[A-Za-z0-9_-]*\d)[A-Za-z0-9_-]{16,}\b/g, '<id>').slice(0, 400);

/** 앱 로그 파일을 읽어 `{ms, level, restart, text}` 목록으로 만든다. restart 는 JVM 세대(0 = 최초, 1.. = kill -9 뒤 재기동). */
function readEntries() {
  const entries = [];
  const files = readdirSync(PRIVATE).filter((f) => /^application(-restart-\d+)?\.log$/.test(f)).sort();
  for (const file of files) {
    const restart = file.includes('restart-') ? Number(file.match(/restart-(\d+)/)[1]) : 0;
    const lines = readFileSync(`${PRIVATE}/${file}`, 'utf8').split('\n');
    for (let seq = 0; seq < lines.length; seq += 1) {
      const line = lines[seq];
      const m = line.match(/^(\d{4}-\d\d-\d\dT[\d:.]+(?:Z|[+-]\d\d:\d\d))\s+(TRACE|DEBUG|INFO|WARN|ERROR)\s/);
      if (!m) continue;
      const ms = Date.parse(m[1]);
      if (Number.isFinite(ms)) entries.push({ ms, seq, level: m[2], restart: String(restart), text: mask(line) });
    }
  }
  return entries;
}

/** 앱 로그를 원래 시각 그대로 Loki 에 올린다(job=atlas-app, level, restart 라벨). 올린 줄 수를 돌려준다. */
export async function pushAppLogs() {
  if (!LOKI) return 0;
  try {
    const streams = new Map();
    for (const e of readEntries()) {
      const key = `${e.level}|${e.restart}`;
      if (!streams.has(key)) streams.set(key, { stream: { job: 'atlas-app', level: e.level, restart: e.restart }, rows: [] });
      streams.get(key).rows.push(e);
    }
    let pushed = 0;
    const payload = { streams: [...streams.values()].map(({ stream, rows }) => {
      rows.sort((a, b) => a.ms - b.ms || a.seq - b.seq);
      pushed += rows.length;
      return { stream, values: rows.map((r) => [`${r.ms}${String(r.seq % 1_000_000).padStart(6, '0')}`, r.text]) };
    }) };
    const res = await fetch(`${LOKI}/loki/api/v1/push`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) });
    if (!res.ok) { log('Loki push 실패', res.status, (await res.text()).slice(0, 200)); return 0; }
    log('Loki push', pushed, '줄');
    return pushed;
  } catch (error) {
    log('Loki push 건너뜀', error.message);
    return 0;
  }
}

/** Loki 질의가 구간 안에서 줄을 돌려줄 때만 Grafana 로그 패널(id 18)을 캡처한다. */
export async function captureLogs(label, fromMs, toMs, logql = APP_LOGQL) {
  try {
    if (!LOKI) return false;
    const url = `${LOKI}/loki/api/v1/query_range?query=${encodeURIComponent(logql)}&start=${fromMs}000000&end=${toMs}000000&limit=500&direction=forward`;
    const body = await (await fetch(url)).json();
    const lines = (body?.data?.result ?? []).reduce((n, s) => n + (s.values?.length ?? 0), 0);
    if (lines === 0) { log('SKIP capture (no logs)', label, logql); return false; }
    capture(label, [[18, 'app-logs']], fromMs, { to: toMs, height: 720 });
    log('capture', label, 'log lines', lines);
    return true;
  } catch (error) {
    log('로그 캡처 건너뜀', label, error.message);
    return false;
  }
}

const tagValue = (span, ...keys) => {
  for (const key of keys) {
    const tag = (span.tags ?? []).find((t) => t.key === key);
    if (tag) return String(tag.value);
  }
  return '';
};

/**
 * 재기동 뒤(fromMs 이후) 복구 worker 가 외부(location 또는 PayPal)를 부른 trace 중 urlPart 를 가진 HTTP client span 이 있는
 * 첫 trace 를 Jaeger UI 로 캡처한다. 없으면 캡처하지 않는다.
 */
export async function captureRecoveryTrace(label, fromMs, toMs, urlPart) {
  try {
    if (!JAEGER) return false;
    const query = `${JAEGER}/api/traces?service=${SERVICE}&start=${fromMs * 1000}&end=${toMs * 1000}&limit=300&lookback=custom`;
    const traces = (await (await fetch(query)).json())?.data ?? [];
    const hit = traces
      .map((trace) => ({ trace, spans: trace.spans ?? [] }))
      .filter(({ spans }) => spans.some((s) => tagValue(s, 'url.full', 'http.url', 'http.target', 'url.path').includes(urlPart)))
      .sort((a, b) => Math.min(...a.spans.map((s) => s.startTime)) - Math.min(...b.spans.map((s) => s.startTime)))[0];
    if (!hit) { log('SKIP capture (no trace)', label, urlPart, 'traces', traces.length); return false; }
    const height = Math.min(1400, 320 + hit.spans.length * 28);
    mkdirSync(`${RESULTS_DIR}/evidence`, { recursive: true });
    const out = `${RESULTS_DIR}/evidence/${label}-trace.png`;
    execFileSync('bash', [`${ROOT}load-tests/evidence/capture-url.sh`, `${JAEGER}/trace/${hit.trace.traceID}`, out, '1600', String(height)],
      { env: { ...process.env, EV_CHROME_BUDGET_MS: '20000' }, stdio: ['ignore', 'ignore', 'inherit'] });
    log('capture', label, 'trace spans', hit.spans.length);
    return true;
  } catch (error) {
    log('trace 캡처 건너뜀', label, error.message);
    return false;
  }
}
