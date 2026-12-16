"""Inject the same request-scoped observer into *archived*, never live, ATLAS sources."""
from pathlib import Path
import sys

ROOT = Path(sys.argv[1]).resolve()
if (ROOT / '.git').exists() or ROOT.parent.name != 'source' or not (ROOT.parent / '.sale-archive').is_file():
    raise SystemExit('expected isolated sale archive, not a checkout')

catalog = ROOT / 'Atlas-catalog/src/main/java/com/atlas/catalog'
application = ROOT / 'Atlas-application/src/main/java/com/atlas/application'
trace = catalog / 'service/SaleTrace.java'
if trace.exists():
    raise SystemExit('already instrumented')

trace.write_text(r'''package com.atlas.catalog.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import org.slf4j.MDC;

public final class SaleTrace {
    private static final String SALT = System.getenv("SALE_TRACE_SALT");
    private SaleTrace() { }

    private static String digest(String value) {
        if (value == null) return "-";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((SALT + ":" + value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static void mark(String event, String key, String value) {
        emit(event, key, value, -1);
    }

    private static void emit(String event, String key, String value, long asOf) {
        String id = MDC.get("requestId");
        if (id == null) return;
        long at = System.currentTimeMillis();
        System.out.println("SALE1335 {\"id\":\"" + id + "\",\"event\":\"" + event
                + "\",\"at\":" + at + ",\"asOf\":" + asOf + ",\"key\":\"" + digest(key)
                + "\",\"value\":\"" + digest(value) + "\"}");
    }

    public static Instant priced(Instant at) {
        emit("priced", null, null, at.toEpochMilli());
        if ("slow".equals(MDC.get("saleProbe"))) {
            try {
                Thread.sleep(1600);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
        return at;
    }
}
''')

def add_import(file):
    return file.read_text().replace('\n\nimport ', '\n\nimport com.atlas.catalog.service.SaleTrace;\nimport ', 1)

def change(text, before, after, count=1):
    if text.count(before) != count:
        raise SystemExit('observer anchor changed: ' + before)
    return text.replace(before, after)

# Only the synthetic slow-fill probe sends this header, on a loopback-only stack.
p = application / 'filter/RequestCorrelationFilter.java'
s = change(p.read_text(), '            chain.doFilter(request, response);',
           '''            if ("slow".equals(request.getHeader("X-Atlas-Probe"))) MDC.put("saleProbe", "slow");
            chain.doFilter(request, response);''')
p.write_text(change(s, '            if (previousRequestId == null)', '''            MDC.remove("saleProbe");
            if (previousRequestId == null)'''))

p = catalog / 'service/impl/ProductServiceImpl.java'
s = add_import(p)
prefix, search = s.split('    private CatalogResponse.ProductListingPage searchInTransaction(', 1)
candidate = 'getOrLoadRank(' in prefix
stamp = 'pricingInstant()' if candidate else 'clock.instant().truncatedTo(ChronoUnit.MICROS)'
search = change(search, 'Instant asOf = ' + stamp + ';', 'Instant asOf = SaleTrace.priced(' + stamp + ');')
if candidate:
    prefix = change(prefix, 'attachVariants(rank.items(), pricingInstant(), true)',
                    'attachVariants(rank.items(), SaleTrace.priced(pricingInstant()), true)')
    prefix = change(prefix, '            readCache.recordPriceFilterBypass();',
                    '            SaleTrace.mark("filter", null, null);\n            readCache.recordPriceFilterBypass();')
    prefix = change(prefix, '        if (rank.items().isEmpty() && rank.nextCursor() == null) return rank;',
                    '''        if (rank.items().isEmpty() && rank.nextCursor() == null) {
            SaleTrace.mark("empty_rank", null, null);
            return rank;
        }''')
p.write_text(prefix + '    private CatalogResponse.ProductListingPage searchInTransaction(' + search)

p = application / 'provider/catalog/RedisCatalogReadCache.java'
s = add_import(p)
s = change(s, '        String value;', '        SaleTrace.mark("read_start", key, null);\n        String value;')
s = change(s, '        if (value == null) {',
           '        SaleTrace.mark("read_done", key, null);\n        if (value == null) {')
s = change(s, '            hits.increment();', '            SaleTrace.mark("read", key, value);\n            hits.increment();')
s = change(s, '            misses.increment();\n            return Optional.empty();',
           '            SaleTrace.mark("miss", key, null);\n            misses.increment();\n            return Optional.empty();')
needle = 'if (cached.isPresent()) return cached.get();'
if s.count(needle) != 3:
    raise SystemExit('resolver shape changed')
for phase in ('hit', 'recheck_hit', 'wait_hit'):
    s = s.replace(needle, 'if (cached.isPresent()) { SaleTrace.mark("' + phase
                  + '", key, null); return cached.get(); }', 1)
s = change(s, 'singleFlightFallback.increment();',
           'SaleTrace.mark("fallback", key, null); singleFlightFallback.increment();', 2)
s = change(s, '                CatalogResponse.ProductListingPage page = loader.get();',
           '                SaleTrace.mark("leader", key, null);\n                CatalogResponse.ProductListingPage page = loader.get();')
s = change(s, '            commands().psetex(key, ttl.toMillis(), json);',
           '''            SaleTrace.mark("writing", key, json);
            commands().psetex(key, ttl.toMillis(), json);
            SaleTrace.mark("stored", key, json);''')
if candidate:
    s = change(s, '            Long result = commands().eval(STORE_RANK_SCRIPT,',
               '            SaleTrace.mark("writing", key, json);\n            Long result = commands().eval(STORE_RANK_SCRIPT,')
    s = change(s, '            if (result == -1L) generationRejected.increment();',
               '''            if (result == 1L) SaleTrace.mark("stored", key, json);
            if (result == -1L) generationRejected.increment();''')
p.write_text(s)
