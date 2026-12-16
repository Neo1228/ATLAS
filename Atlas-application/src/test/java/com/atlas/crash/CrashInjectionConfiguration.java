package com.atlas.crash;

import com.atlas.order.service.LocationClient;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.dto.request.PaymentRequest;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.MethodExecutionContext;
import net.ttddyy.dsproxy.listener.MethodExecutionListener;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import net.ttddyy.dsproxy.support.ProxyDataSource;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.util.ClassUtils;

/**
 * test scope 전용 crash 주입 배선. production 코드에 훅을 두지 않고 기존 seam 세 곳을 감싼다.
 *
 * <ul>
 *   <li>DataSource: datasource-proxy의 commit과 auto-commit 쓰기 질의 훅(DB 경계)
 *   <li>{@link PaymentProvider}: PayPal로 나가는 호출 앞뒤(외부 경계)
 *   <li>{@link LocationClient}: location으로 나가는 호출 앞뒤(외부 경계)
 * </ul>
 */
@TestConfiguration(proxyBeanMethods = false)
public class CrashInjectionConfiguration {
    private static final Set<String> PROVIDER_COMMANDS = Set.of("perform", "completeApproval", "refund");
    private static final Set<String> LOCATION_COMMANDS =
            Set.of("reserve", "cancel", "claim", "release", "restore", "restock");

    @Bean
    CrashSwitch crashSwitch() {
        return new CrashSwitch();
    }

    @Bean
    static BeanPostProcessor crashInjectionPostProcessor(ObjectProvider<CrashSwitch> switches) {
        Supplier<CrashSwitch> crash = switches::getObject;
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ProxyDataSource) return bean;
                if (bean instanceof DataSource dataSource) {
                    DatabaseBoundaries boundaries = new DatabaseBoundaries(crash);
                    return ProxyDataSourceBuilder.create(dataSource).name(beanName)
                            .listener(boundaries).methodListener(boundaries).build();
                }
                if (bean instanceof PaymentProvider) return externalProxy(bean, PaymentProvider.class,
                        PROVIDER_COMMANDS, crash);
                if (bean instanceof LocationClient) return externalProxy(bean, LocationClient.class,
                        LOCATION_COMMANDS, crash);
                return bean;
            }
        };
    }

    private static Object externalProxy(Object target, Class<?> contract, Set<String> commands,
            Supplier<CrashSwitch> crash) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (!commands.contains(method.getName())) return invoke(method, target, args);
            String label = contract.getSimpleName() + "." + method.getName() + detail(args);
            CrashSwitch current = crash.get();
            int ordinal = current.enter("EXTERNAL", () -> label);
            Object result;
            try {
                result = invoke(method, target, args);
            } catch (Throwable rejected) {
                // 상대가 거절 응답을 줬어도 응답을 받은 뒤 저장 전에 죽는 지점은 있다.
                current.exit(ordinal, "EXTERNAL", () -> label);
                throw rejected;
            }
            current.exit(ordinal, "EXTERNAL", () -> label);
            return result;
        };
        return Proxy.newProxyInstance(contract.getClassLoader(),
                ClassUtils.getAllInterfaces(target), handler);
    }

    private static String detail(Object[] args) {
        if (args != null && args.length > 0 && args[0] instanceof PaymentRequest request) {
            return "(" + request.operation() + ")";
        }
        return "";
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw exception.getTargetException();
        }
    }

    /**
     * DB 경계. auto-commit 연결의 쓰기 질의는 그 자체가 commit 하나이고, transaction 연결은 쓰기 질의가 있었던
     * commit만 경계다(읽기 전용 commit은 durable 상태를 바꾸지 않는다).
     */
    private static final class DatabaseBoundaries implements QueryExecutionListener, MethodExecutionListener {
        private static final Pattern WRITE = Pattern.compile(
                "(?is)^\\s*(insert|update|delete|merge)\\b|^\\s*with\\b.*\\b(insert\\s+into|update|delete\\s+from)\\b");
        private static final Pattern TABLE = Pattern.compile(
                "(?i)\\b(?:insert\\s+into|update|delete\\s+from|merge\\s+into)\\s+([a-z_][a-z0-9_]*)");

        private final Supplier<CrashSwitch> crash;
        private final Map<String, Set<String>> written = new ConcurrentHashMap<>();
        private final ThreadLocal<Integer> pending = ThreadLocal.withInitial(() -> -1);

        DatabaseBoundaries(Supplier<CrashSwitch> crash) {
            this.crash = crash;
        }

        @Override
        public void beforeQuery(ExecutionInfo info, List<QueryInfo> queries) {
            String sql = queries.isEmpty() ? "" : queries.getFirst().getQuery();
            if (!WRITE.matcher(sql).find()) return;
            // 시험 코드가 직접 거는 정리 질의(lease 되감기 등)는 saga의 경계가 아니다.
            if (CrashStackLabel.callers().isEmpty()) return;
            boolean autoCommit;
            try {
                autoCommit = info.getStatement().getConnection().getAutoCommit();
            } catch (SQLException closed) {
                return;
            }
            Set<String> tables = tables(sql);
            if (tables.isEmpty()) return;
            if (autoCommit) {
                pending.set(crash.get().enter("DB_AUTOCOMMIT", () -> label(tables)));
            } else {
                written.computeIfAbsent(info.getConnectionId(), id -> ConcurrentHashMap.newKeySet()).addAll(tables);
            }
        }

        @Override
        public void afterQuery(ExecutionInfo info, List<QueryInfo> queries) {
            int ordinal = pending.get();
            if (ordinal < 0) return;
            pending.set(-1);
            if (!info.isSuccess()) return;
            Set<String> tables = tables(queries.getFirst().getQuery());
            crash.get().exit(ordinal, "DB_AUTOCOMMIT", () -> label(tables));
        }

        @Override
        public void beforeMethod(MethodExecutionContext context) {
            if (!(context.getTarget() instanceof Connection)) return;
            String name = context.getMethod().getName();
            String connectionId = context.getConnectionInfo().getConnectionId();
            if (name.equals("commit")) {
                Set<String> tables = written.get(connectionId);
                if (tables != null && !tables.isEmpty()) {
                    Set<String> snapshot = new TreeSet<>(tables);
                    pending.set(crash.get().enter("DB_COMMIT", () -> label(snapshot)));
                }
            } else if (name.equals("rollback") || name.equals("close")) {
                written.remove(connectionId);
            }
        }

        @Override
        public void afterMethod(MethodExecutionContext context) {
            if (!(context.getTarget() instanceof Connection)
                    || !context.getMethod().getName().equals("commit")) {
                return;
            }
            String connectionId = context.getConnectionInfo().getConnectionId();
            int ordinal = pending.get();
            pending.set(-1);
            Set<String> tables = written.remove(connectionId);
            if (context.getThrown() != null || ordinal < 0 || tables == null) return;
            Set<String> snapshot = new TreeSet<>(tables);
            crash.get().exit(ordinal, "DB_COMMIT", () -> label(snapshot));
        }

        private static Set<String> tables(String sql) {
            Set<String> tables = new TreeSet<>();
            Matcher matcher = TABLE.matcher(sql);
            while (matcher.find()) {
                // "ON CONFLICT DO UPDATE SET"의 SET은 table이 아니다. FX quote는 파생 캐시라 saga 경계가 아니다.
                String table = matcher.group(1).toLowerCase();
                if (!table.equals("set") && !table.equals("payment_fx_quote")) tables.add(table);
            }
            return tables;
        }

        private static String label(Set<String> tables) {
            return tables + " @ " + CrashStackLabel.callers();
        }
    }
}
