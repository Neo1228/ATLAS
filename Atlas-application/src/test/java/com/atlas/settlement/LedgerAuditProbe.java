package com.atlas.settlement;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/** 요청 스레드 안에서만 원장 쓰기와 그 쓰기를 확정한 커밋을 짝짓는다. SQL 인자는 기록하지 않는다. */
public final class LedgerAuditProbe extends DelegatingDataSource {
    public record Query(int ordinal, long start, long end, String state) {
    }

    @FunctionalInterface
    public interface Hook {
        void invoke(int ordinal, Statement statement) throws SQLException;
    }

    public static final class Trace {
        private final List<Query> queries = new ArrayList<>();
        private long acquiredNanos;
        private long committed;
        private int commits;

        public long committed() { return committed; }
        public long acquiredNanos() { return acquiredNanos; }
        public int commits() { return commits; }
        public List<Query> queries() { return List.copyOf(queries); }
    }

    private final ThreadLocal<Trace> local = new ThreadLocal<>();
    private volatile Hook before = (ordinal, statement) -> {};
    private volatile Hook after = (ordinal, statement) -> {};

    public LedgerAuditProbe(DataSource target) {
        super(target);
    }

    public void before(Hook hook) { before = hook; }
    public void after(Hook hook) { after = hook; }

    public Trace begin() {
        var trace = new Trace();
        local.set(trace);
        return trace;
    }

    public void end() {
        local.remove();
    }

    @Override
    public Connection getConnection() throws SQLException {
        long start = System.nanoTime();
        try {
            return wrap(super.getConnection());
        } finally {
            if (local.get() != null) local.get().acquiredNanos += System.nanoTime() - start;
        }
    }

    private Connection wrap(Connection raw) {
        boolean[] posting = {false};
        return Connection.class.cast(Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    Object result = call(raw, method, args);
                    if ("prepareStatement".equals(method.getName())) {
                        return statement(PreparedStatement.class, (Statement) result, (String) args[0], posting);
                    }
                    if ("createStatement".equals(method.getName())) {
                        return statement(Statement.class, (Statement) result, "", posting);
                    }
                    if ("commit".equals(method.getName()) && posting[0] && local.get() != null) {
                        var trace = local.get();
                        trace.committed = System.nanoTime();
                        trace.commits++;
                    }
                    if ("commit".equals(method.getName()) || "rollback".equals(method.getName())) posting[0] = false;
                    return result;
                }));
    }

    private Object statement(Class<?> api, Statement raw, String prepared, boolean[] posting) {
        return Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (proxy, method, args) -> {
            if (!method.getName().startsWith("execute")) return call(raw, method, args);
            String sql = args != null && args.length > 0 && args[0] instanceof String value ? value : prepared;
            if (sql.startsWith("SELECT '") && sql.contains(" AS check_name,")) {
                int index = LedgerAuditOracle.QUERIES.indexOf(sql);
                if (index < 0) throw new SQLException("원본과 다른 점검 질의");
                return query(raw, method, args, index + 1);
            }
            Object result = call(raw, method, args);
            if (local.get() != null && sql.toLowerCase(Locale.ROOT).contains("insert into settlement_journal")) {
                posting[0] = true;
            }
            return result;
        });
    }

    private Object query(Statement raw, Method method, Object[] args, int ordinal) throws Throwable {
        var trace = local.get();
        long start = System.nanoTime();
        String state = "00000";
        try {
            before.invoke(ordinal, raw);
            Object result = call(raw, method, args);
            after.invoke(ordinal, raw);
            return result;
        } catch (SQLException failure) {
            state = failure.getSQLState();
            throw failure;
        } finally {
            if (trace != null) trace.queries.add(new Query(ordinal, start, System.nanoTime(), state));
        }
    }

    private static Object call(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
