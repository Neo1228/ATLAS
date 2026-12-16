import com.sun.management.OperatingSystemMXBean;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.management.MBeanServer;
import javax.management.ObjectName;

/**
 * Audit-stack premain only. No transformer or remote JMX. Samples from both JVMs
 * have the same clock, resolution, format and independently generated boot IDs.
 */
public final class ProcessProbe {
    private static final OperatingSystemMXBean OS =
            ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final MBeanServer BEANS = ManagementFactory.getPlatformMBeanServer();
    private static final String BOOT = UUID.randomUUID().toString();

    private ProcessProbe() {}

    public static void premain(String role, Instrumentation instrumentation) throws IOException {
        if (!"app".equals(role) && !"location".equals(role)) throw new IllegalArgumentException("probe role");
        // An isolated port on the scratch network plus a random loopback binding on the host.
        // No configuration, class names, headers or system properties are exposed.
        HttpServer clock = HttpServer.create(new InetSocketAddress(18191), 8);
        clock.createContext("/time", exchange -> {
            try (exchange) {
                byte[] body = Long.toString(System.currentTimeMillis()).getBytes(StandardCharsets.US_ASCII);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        // The time endpoint must not keep an otherwise failed application alive.
        Thread.ofPlatform().daemon(true).name("audit-clock-start").start(clock::start);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> clock.stop(0)));
        if (!Boolean.parseBoolean(System.getenv("TRANSPORT_SAMPLES"))) return;
        var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .daemon(true).name("reservation-transport-probe").factory());
        var file = Path.of("/results", role + ".csv");
        boolean first = !Files.exists(file);
        var csv = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.US_ASCII,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
        if (first) csv.println("ms,boot,cpu_ns,heap_bytes,gc_ms,throttled_us,pool,waiting,active,idle");
        timer.scheduleAtFixedRate(() -> {
            try {
                sample(csv, role.equals("app") ? "audit-order" : "audit-location");
                if (csv.checkError()) throw new IOException("probe CSV");
            } catch (Exception failure) {
                // Never turn an absent sample into zero CPU or zero waits.
                System.err.println("Reservation audit stopped: " + failure.getClass().getSimpleName());
                timer.shutdown();
                csv.close();
            }
        }, 0, 1, TimeUnit.SECONDS);
    }

    private static void sample(PrintWriter csv, String poolName) throws Exception {
        long now = System.currentTimeMillis();
        long cpu = OS.getProcessCpuTime();
        long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        long gc = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(GarbageCollectorMXBean::getCollectionTime).filter(v -> v >= 0).sum();
        long throttled = -1;
        Path stat = Path.of("/sys/fs/cgroup/cpu.stat");
        if (Files.isReadable(stat)) {
            for (String field : Files.readAllLines(stat)) {
                if (field.startsWith("throttled_usec ")) throttled = Long.parseLong(field.split(" ")[1]);
            }
        }
        String pool = ",,,";
        for (ObjectName name : BEANS.queryNames(new ObjectName("com.zaxxer.hikari:*"), null)) {
            String type = name.getKeyProperty("type");
            if (("Pool (" + poolName + ")").equals(type)
                    || ("Pool".equals(type) && poolName.equals(name.getKeyProperty("name")))) {
                pool = poolName + "," + BEANS.getAttribute(name, "ThreadsAwaitingConnection")
                        + "," + BEANS.getAttribute(name, "ActiveConnections")
                        + "," + BEANS.getAttribute(name, "IdleConnections");
            }
        }
        csv.println(now + "," + BOOT + "," + cpu + "," + heap + "," + gc + "," + throttled + "," + pool);
    }
}
