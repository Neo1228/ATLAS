// 실제 ATLAS + 실제 PayPal Sandbox 실험 하네스가 공유하는 세션 도구(계정·카탈로그·checkout fixture,
// headless Chromium 구매자 승인, PayPal 직접 조회). real-flow.mjs(장애 주입)와
// ../split-location-e2e/flow.mjs(location 분할 취소)가 같은 구현을 쓴다.
//
// - PayPal 호출은 stub 없이 실제 Sandbox로 간다. 구매자 승인은 Sandbox 구매자 계정으로 headless Chromium이
//   실제 PayPal 승인 화면에서 수행한다.
// - 자격 증명·토큰·승인 URL·PayPal 주문 ID는 출력하거나 결과 파일에 남기지 않는다.
// - BOK ECOS 키가 없으므로 FX 스냅샷만 SYNTHETIC_FIXTURE로 명시해 DB에 넣는다(createCheckout).
import { readFileSync, mkdirSync } from 'node:fs';
import { chromium } from 'playwright';

const SYNTHETIC_RATE = '1400.0000000000'; // 실측 환율 아님: SYNTHETIC_FIXTURE
export const now = () => performance.now();
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
export const uuidOnly = (v) => { if (!/^[0-9a-f-]{36}$/i.test(v)) throw new Error('UUID 아님'); return v; };

/**
 * @param {object} cfg
 * @param {string} cfg.root 저장소 루트(.env.local 위치, 끝 슬래시 포함)
 * @param {string} cfg.base ATLAS URL(loopback)
 * @param {string} cfg.mail Mailpit URL(loopback)
 * @param {string} cfg.privateDir 임시 비밀 파일 디렉터리(acctpw)
 * @param {(query: string) => string} cfg.sql 앱 PostgreSQL 질의 실행기(FX fixture 삽입용)
 * @param {string} cfg.run 실행 식별자(계정·SKU 이름 접두사)
 * @param {number} cfg.unitPriceWon SKU 단가
 * @param {number} [cfg.initialStock] 모놀리스 재고 초기량(location 예약 모드에서는 쓰이지 않는다)
 * @param {string} [cfg.productName]
 * @param {string} [cfg.productDescription]
 */
export function createSandboxSession(cfg) {
  const { root: ROOT, base: BASE, mail: MAIL, privateDir: PRIVATE, sql, run: RUN, unitPriceWon: UNIT_PRICE_WON } = cfg;
  const INITIAL_STOCK = cfg.initialStock ?? 500;
  const PRODUCT_NAME = cfg.productName ?? '실제 Sandbox 장애 실험';
  const PRODUCT_DESCRIPTION = cfg.productDescription ?? 'EXP-050 실험 상품';
  for (const url of [BASE, MAIL]) {
    if (!/^http:\/\/127\.0\.0\.1:\d+$/.test(url)) throw new Error('loopback URL 만 허용한다');
  }

  const envLocal = Object.fromEntries(readFileSync(`${ROOT}.env.local`, 'utf8').split('\n')
    .filter((l) => /^[A-Z_]+=/.test(l)).map((l) => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]));
  for (const k of ['PAYPAL_CLIENT_ID', 'PAYPAL_CLIENT_SECRET', 'PAYPAL_SANDBOX_BUYER_EMAIL', 'PAYPAL_SANDBOX_BUYER_PASSWORD']) {
    if (!envLocal[k]) throw new Error(`.env.local 에 ${k} 가 없다`);
  }
  if (envLocal.PAYPAL_BASE_URL !== 'https://api-m.sandbox.paypal.com') throw new Error('Sandbox 전용');
  const ACCOUNT_PASSWORD = readFileSync(`${PRIVATE}/acctpw`, 'utf8').trim();

  // ---------- 공통 HTTP ----------
  async function api(method, path, { token, body, headers = {}, timeoutMs = 60_000 } = {}) {
    const start = now();
    try {
      const res = await fetch(`${BASE}${path}`, {
        method,
        headers: { ...(body ? { 'Content-Type': 'application/json' } : {}), ...(token ? { Authorization: `Bearer ${token}` } : {}), ...headers },
        body: body ? JSON.stringify(body) : undefined,
        signal: AbortSignal.timeout(timeoutMs),
      });
      const text = await res.text();
      let json = null;
      try { json = text ? JSON.parse(text) : null; } catch { /* 본문 형식은 기록하지 않는다 */ }
      return { status: res.status, json, ms: now() - start };
    } catch (error) {
      return { status: 0, json: null, ms: now() - start, error: error.name };
    }
  }
  function expect(res, status, op) {
    if (res.status !== status) throw new Error(`${op}: HTTP ${res.status} ${res.json?.code ?? ''} ${JSON.stringify(res.json ?? {}).slice(0, 240)}`.trim());
    return res.json;
  }

  // ---------- PayPal 진실 원천(직접 연결, Toxiproxy 미경유) ----------
  let paypalToken = null;
  async function paypalDirect(path) {
    if (!paypalToken) {
      const basic = Buffer.from(`${envLocal.PAYPAL_CLIENT_ID}:${envLocal.PAYPAL_CLIENT_SECRET}`).toString('base64');
      const r = await fetch('https://api-m.sandbox.paypal.com/v1/oauth2/token', {
        method: 'POST', headers: { Authorization: `Basic ${basic}`, 'Content-Type': 'application/x-www-form-urlencoded' }, body: 'grant_type=client_credentials',
      });
      if (!r.ok) throw new Error(`PayPal 직접 OAuth 실패: ${r.status}`);
      paypalToken = (await r.json()).access_token;
    }
    const r = await fetch(`https://api-m.sandbox.paypal.com${path}`, { headers: { Authorization: `Bearer ${paypalToken}` } });
    if (!r.ok) throw new Error(`PayPal 직접 조회 실패: ${r.status}`);
    return r.json();
  }
  async function paypalTruth(providerOrderId) {
    if (!providerOrderId) return { orderStatus: null, completedCaptures: 0, authorizations: [] };
    const order = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(providerOrderId)}`);
    const payments = order.purchase_units?.[0]?.payments ?? {};
    const captures = (payments.captures ?? []).filter((c) => c.status === 'COMPLETED');
    return {
      orderStatus: order.status,
      completedCaptures: captures.length,
      capturedMinor: captures.reduce((s, c) => s + Math.round(Number(c.amount.value) * 100), 0),
      authorizations: (payments.authorizations ?? []).map((a) => a.status),
    };
  }

  // ---------- 계정·카탈로그 fixture (실제 앱 API) ----------
  async function verificationToken(email) {
    for (let i = 0; i < 30; i += 1) {
      const s = await (await fetch(`${MAIL}/api/v1/search?query=${encodeURIComponent(`to:${email}`)}&limit=5`)).json();
      const id = s.messages?.[0]?.ID;
      if (id) {
        const m = await (await fetch(`${MAIL}/api/v1/message/${id}`)).json();
        const match = (m.Text || '').match(/one-time token:\s*(\S+)/i);
        if (match) return match[1];
      }
      await sleep(500);
    }
    throw new Error('검증 메일 없음');
  }
  async function account(role, index, emailOverride = null) {
    const email = emailOverride ?? `${RUN}-${role}-${index}@example.test`;
    expect(await api('POST', '/api/auth/signup', { body: { email, password: ACCOUNT_PASSWORD } }), 202, 'signup');
    expect(await api('POST', '/api/auth/verify-email', { body: { token: await verificationToken(email) } }), 204, 'verify');
    const login = async () => {
      const body = expect(await api('POST', '/api/auth/login', { body: { email, password: ACCOUNT_PASSWORD } }), 200, 'login');
      return body.tokens ?? body;
    };
    return { ...(await login()), email, relogin: login };
  }
  async function setupCatalog(emailOverride = null, skuOverride = null) {
    const seller = await account('seller', 0, emailOverride);
    const sellerId = expect(await api('POST', '/api/sellers', { token: seller.accessToken }), 201, 'seller').sellerId;
    const sellerToken = (await seller.relogin()).accessToken;
    const product = expect(await api('POST', `/api/sellers/${sellerId}/products`,
      { token: sellerToken, body: { name: `${PRODUCT_NAME} ${RUN}`, description: PRODUCT_DESCRIPTION } }), 201, 'product');
    const skuId = skuOverride ?? `${RUN}-sku`;
    expect(await api('POST', `/api/sellers/${sellerId}/products/${product.productId}/skus`,
      { token: sellerToken, body: { skuId, priceWon: UNIT_PRICE_WON, initialStock: INITIAL_STOCK } }), 201, 'sku');
    return { sellerId, skuId, seller };
  }
  /**
   * @param {object} [options]
   * @param {(query: string) => Promise<unknown>} [options.sqlAsync] 주면 FX fixture INSERT 를 이 함수로 보낸다(포화 측정이 docker exec 를 건마다 띄우지 않게
   *   상주 psql 연결을 쓰는 용도). 이 경우 삽입 확인 SELECT 는 생략하고, fixture 가 없으면 결제 제출이 환율 조회 실패로 드러난다.
   */
  async function createCheckout(catalog, buyer, n, quantity = 1, options = {}) {
    const ref = encodeURIComponent(buyer.buyerRef);
    expect(await api('PUT', `/api/buyers/${ref}/cart/items/${catalog.sellerId}/${encodeURIComponent(catalog.skuId)}`,
      { token: buyer.accessToken, body: { quantity } }), 200, 'cart');
    const checkout = expect(await api('POST', `/api/buyers/${ref}/cart/checkout`,
      { token: buyer.accessToken, headers: { 'Idempotency-Key': `${RUN}-checkout-${n}` } }), 200, 'checkout');
    const checkoutId = uuidOnly(checkout.checkoutId);
    // FX 만 합성: ATLAS 는 결제 제출 시 attempt 행을 INSERT ... ON CONFLICT DO NOTHING 으로
    // 만든다. 같은 checkout 의 NOT_STARTED 행을 FX 스냅샷과 함께 먼저 넣어 BOK ECOS 조회를
    // 건너뛴다. 실제 PayPal 금액은 이 스냅샷으로 결정되고 ADR-0030 불변식은 그대로 검증된다.
    const totalWon = Number(checkout.totalWon);
    if (!Number.isInteger(totalWon) || totalWon <= 0 || totalWon > 10_000) throw new Error('소액 checkout 만 허용한다');
    const insert = `INSERT INTO payment_attempt (attempt_id, checkout_id, state, payment_phase, authorization_active, total_won,
        provider_currency, provider_amount_minor, fx_rate_won_per_usd, fx_rate_source, fx_rate_as_of)
      VALUES (uuidv7(), '${checkoutId}', 'NOT_STARTED', 'AUTHORIZATION', false, ${totalWon},
        'USD', round(${totalWon}::numeric / ${SYNTHETIC_RATE} * 100), ${SYNTHETIC_RATE}, 'SYNTHETIC_FIXTURE', current_date);`;
    if (options.sqlAsync) {
      await options.sqlAsync(insert);
      return { checkoutId, buyer };
    }
    sql(insert);
    const inserted = sql(`SELECT count(*) FROM payment_attempt WHERE checkout_id = '${checkoutId}' AND fx_rate_source = 'SYNTHETIC_FIXTURE' AND state = 'NOT_STARTED';`);
    if (inserted !== '1') throw new Error('FX fixture attempt 생성 실패');
    return { checkoutId, buyer };
  }

  // ---------- campaign 주문(주문 단위 결제 경로, order_payment_process) ----------
  /** 같은 SKU 에 admission policy 를 두고 campaign 하나를 만들어 연다(policy 가 없으면 대기열 참가가 400). 판매자 토큰으로 호출한다. */
  async function setupCampaign(catalog, queueTicketTtlSeconds = 900, maxActiveCheckouts = 10) {
    const sellerToken = (await catalog.seller.relogin()).accessToken;
    expect(await api('PUT', `/api/sellers/${catalog.sellerId}/skus/${encodeURIComponent(catalog.skuId)}/admission-policy`,
      { token: sellerToken, body: { maxActiveCheckouts } }), 200, 'admission-policy');
    const campaign = expect(await api('POST', '/api/campaigns',
      { token: sellerToken, body: { sellerId: catalog.sellerId, skuId: catalog.skuId, queueTicketTtlSeconds } }), 201, 'campaign');
    const campaignId = uuidOnly(campaign.campaignId);
    expect(await api('POST', `/api/campaigns/${campaignId}/open`, { token: sellerToken }), 200, 'campaign-open');
    return { campaignId };
  }
  /**
   * 대기열 참가, ticket 로 주문 시작(RESERVED), FX fixture 삽입까지. 결제 제출은 호출자가 한다.
   * FX fixture 는 checkout 경로와 같은 방식이고 order_id 소유 행으로 넣는다(payment_attempt 의 owner 는 order_id 와 checkout_id 중 하나).
   */
  async function startCampaignOrder(catalog, campaign, buyer, n) {
    const ticket = expect(await api('POST', `/api/campaigns/${campaign.campaignId}/tickets`,
      { token: buyer.accessToken, headers: { 'Idempotency-Key': `${RUN}-ticket-${n}` }, body: { skuId: catalog.skuId, buyerRef: buyer.buyerRef } }), 201, 'ticket');
    const started = await api('POST', `/api/campaigns/${campaign.campaignId}/tickets/${uuidOnly(ticket.ticketId)}/checkout`, { token: buyer.accessToken });
    if (started.status !== 200) throw new Error(`campaign 주문 시작: HTTP ${started.status} ${started.json?.code ?? ''} ticket=${ticket.status}`);
    const order = started.json;
    const orderId = uuidOnly(order.orderId);
    const totalWon = Number(order.totalPriceWon);
    if (order.state !== 'RESERVED') throw new Error(`campaign 주문 상태가 RESERVED 가 아니다: ${order.state}`);
    if (!Number.isInteger(totalWon) || totalWon <= 0 || totalWon > 10_000) throw new Error('소액 주문만 허용한다');
    sql(`INSERT INTO payment_attempt (attempt_id, order_id, state, payment_phase, authorization_active, total_won,
        provider_currency, provider_amount_minor, fx_rate_won_per_usd, fx_rate_source, fx_rate_as_of)
      VALUES (uuidv7(), '${orderId}', 'NOT_STARTED', 'AUTHORIZATION', false, ${totalWon},
        'USD', round(${totalWon}::numeric / ${SYNTHETIC_RATE} * 100), ${SYNTHETIC_RATE}, 'SYNTHETIC_FIXTURE', current_date);`);
    const inserted = sql(`SELECT count(*) FROM payment_attempt WHERE order_id = '${orderId}' AND fx_rate_source = 'SYNTHETIC_FIXTURE' AND state = 'NOT_STARTED';`);
    if (inserted !== '1') throw new Error('FX fixture attempt 생성 실패');
    return { orderId, ticketId: ticket.ticketId, ticketStatus: ticket.status, totalWon, buyer };
  }

  // ---------- 실제 PayPal 승인(headless) ----------
  let browser;
  async function approve(approvalUrl) {
    if (!browser) browser = await chromium.launch({ headless: true });
    // 승인마다 새 컨텍스트: 이전 승인의 PayPal 로그인 세션이 화면 순서를 바꾸지 않게 한다.
    const context = await browser.newContext({ locale: 'en-US' });
    const page = await context.newPage();
    let returnUrl = null;
    // 브라우저가 ATLAS return URL 로 돌아오는 순간을 가로채서, capture 호출은 실험 코드가
    // 장애 조건을 건 뒤 직접 수행한다.
    await page.route(`${BASE}/**`, async (route) => {
      returnUrl = route.request().url();
      await route.fulfill({ status: 204, body: '' });
    });
    page.setDefaultTimeout(15_000);
    try {
      // 실제 Sandbox 화면 순서(2026-11 확인): 이메일 → 비밀번호 → 결제 검토 → 승인 버튼 → return_url.
      await page.goto(approvalUrl, { waitUntil: 'domcontentloaded', timeout: 60_000 });
      await page.locator('#email').fill(envLocal.PAYPAL_SANDBOX_BUYER_EMAIL);
      await page.locator('#btnNext').click();
      await page.locator('#password').fill(envLocal.PAYPAL_SANDBOX_BUYER_PASSWORD);
      await page.locator('#btnLogin').click();
      await page.locator('[data-testid="submit-button-initial"]').click({ timeout: 45_000 });
      const deadline = Date.now() + 45_000;
      while (!returnUrl && Date.now() < deadline) await sleep(250);
      if (!returnUrl) throw new Error('PayPal 승인 후 return URL 로 돌아오지 않았다');
      const u = new URL(returnUrl);
      if (u.origin !== BASE || !/^\/api\/(checkouts|orders)\/[0-9a-f-]{36}\/payment\/return$/.test(u.pathname)) throw new Error('예상 밖 return URL');
      return `${u.pathname}${u.search}`;
    } catch (error) {
      mkdirSync(`${PRIVATE}/shots`, { recursive: true });
      await page.screenshot({ path: `${PRIVATE}/shots/approve-${Date.now()}.png` }).catch(() => {});
      throw error;
    } finally {
      await context.close();
    }
  }

  const closeBrowser = async () => { await browser?.close(); };
  return {
    envLocal, ACCOUNT_PASSWORD, api, expect, paypalDirect, paypalTruth, verificationToken, account,
    setupCatalog, createCheckout, setupCampaign, startCampaignOrder, approve, closeBrowser,
  };
}
