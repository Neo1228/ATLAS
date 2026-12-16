package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import com.atlas.admission.config.AdmissionLimits;
import com.atlas.order.config.ReturnPolicy;
import com.atlas.order.service.impl.ReturnRecommendationRules;
import java.time.Duration;
import org.junit.jupiter.api.Nested;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

/**
 * 환경 변수 이름이 실제 설정 키에 닿는지 고정합니다(ADR-0127, D-217).
 *
 * <p>배경: Spring 의 환경 변수 relaxed binding 은 점만 밑줄로 바꿉니다. 설정 키에 하이픈이 있으면
 * ({@code atlas.llm.base-url}, {@code atlas.checkout-buyer-limit.open-checkouts},
 * {@code atlas.order-inventory-reservation.recovery.poll-interval}) 환경 변수
 * {@code ATLAS_LLM_BASE_URL} 같은 이름은 그 키에 닿지 않습니다. {@code application.yml} 에
 * {@code ${ENV_KEY:기본값}} 매핑이 없으면 compose 가 넘긴 값은 조용히 무시됩니다.
 *
 * <p>이 시험은 compose 의 {@code application} 서비스와 {@code .env.example} 이 약속하는 환경 변수가
 * (1) {@code application.yml} 의 명시적 {@code ${KEY}} 매핑, (2) 코드가 읽는 키와 같은 이름,
 * (3) 하이픈 없는 키의 relaxed binding 중 하나로 실제 설정에 닿는지 확인합니다.
 *
 * <p>애플리케이션 컨텍스트를 띄우지 않고 저장소 파일만 읽습니다. Gradle 테스트 작업 디렉터리는 모듈 루트이므로
 * {@code compose.yaml} 이 있는 저장소 루트를 위로 거슬러 찾습니다.
 */
class ConfigEnvVarReachabilityTest {

    private static final Pattern ENV_PROPERTY = Pattern.compile("\\$\\{([^}:]+)");
    private static final Pattern CONDITIONAL = Pattern.compile("@ConditionalOnProperty\\(([^)]*)\\)", Pattern.DOTALL);
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern PREFIX = Pattern.compile("prefix\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern APP_ENV_LINE = Pattern.compile("^ {6}([A-Z][A-Z0-9_]+):.*$");
    private static final Pattern SERVICE_START = Pattern.compile("^ {2}[a-z][a-z0-9-]*:.*$");
    private static final Pattern ENV_EXAMPLE_KEY = Pattern.compile("^#?\\s*([A-Z][A-Z0-9_]+)=", Pattern.MULTILINE);

    private static Path repoRoot() {
        Path current = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++) {
            if (Files.exists(current.resolve("compose.yaml"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("compose.yaml 이 있는 저장소 루트를 찾지 못했습니다");
    }

    private static List<Path> moduleFiles(Path root, String directory, String suffix) throws IOException {
        List<Path> found = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path base = module.resolve(directory);
                if (!Files.isDirectory(base)) {
                    continue;
                }
                try (Stream<Path> walk = Files.walk(base)) {
                    walk.filter(Files::isRegularFile)
                            .filter(path -> path.getFileName().toString().endsWith(suffix))
                            .forEach(found::add);
                }
            }
        }
        return found;
    }

    private static String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    /** 코드가 읽는 설정 키. {@code ${atlas.a.b:기본값}} 의 키와 @ConditionalOnProperty 의 prefix.name 을 모읍니다. */
    private static Set<String> codeKeys(Path root) throws IOException {
        Set<String> keys = new LinkedHashSet<>();
        for (Path file : moduleFiles(root, "src/main/java", ".java")) {
            String source = read(file);
            Matcher value = ENV_PROPERTY.matcher(source);
            while (value.find()) {
                keys.add(value.group(1).strip());
            }
            Matcher conditional = CONDITIONAL.matcher(source);
            while (conditional.find()) {
                String annotation = conditional.group(1);
                Matcher prefix = PREFIX.matcher(annotation);
                int nameAt = annotation.indexOf("name");
                if (!prefix.find() || nameAt < 0) {
                    continue;
                }
                Matcher name = QUOTED.matcher(annotation.substring(nameAt));
                while (name.find()) {
                    keys.add(prefix.group(1) + "." + name.group(1));
                }
            }
        }
        return keys;
    }

    /** application*.yml 한 파일이 선언한 key. 목록 항목은 무시합니다. */
    private static Set<String> yamlKeys(Path file) throws IOException {
        Set<String> keys = new LinkedHashSet<>();
        List<Integer> indents = new ArrayList<>();
        List<String> path = new ArrayList<>();
        for (String line : read(file).split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.equals("---") || !trimmed.contains(":")) {
                continue;
            }
            int indent = line.length() - line.stripLeading().length();
            while (!indents.isEmpty() && indents.get(indents.size() - 1) >= indent) {
                indents.remove(indents.size() - 1);
                path.remove(path.size() - 1);
            }
            String key = trimmed.substring(0, trimmed.indexOf(':')).strip();
            if (key.isEmpty()) {
                continue;
            }
            indents.add(indent);
            path.add(key);
            if (trimmed.indexOf(':') < trimmed.length() - 1) {
                keys.add(String.join(".", path));
            }
        }
        return keys;
    }

    /** main application*.yml 이 선언한 키와 그 파일들이 매핑하는 환경 변수 텍스트. */
    private static String yamlDeclarations(Path root, Set<String> keys) throws IOException {
        StringBuilder raw = new StringBuilder();
        for (Path file : moduleFiles(root, "src/main/resources", ".yml")) {
            if (!file.getFileName().toString().startsWith("application")) {
                continue;
            }
            raw.append(read(file)).append('\n');
            keys.addAll(yamlKeys(file));
        }
        return raw.toString();
    }

    private static Path baseApplicationYaml(Path root) throws IOException {
        // 모듈 순회 순서에 따라 다른 모듈의 application.yml을 기준으로 잡으면 profile 중복 검사가
        // 환경마다 달라진다. profile 파일이 있는 application 모듈의 base를 고정한다.
        Path path = root.resolve("Atlas-application/src/main/resources/application.yml");
        if (!Files.exists(path)) {
            throw new IllegalStateException("application.yml 을 찾지 못했습니다");
        }
        return path;
    }

    /** compose 의 특정 서비스 블록. 다음 서비스 줄(2칸 들여쓰기)에서 끝납니다. */
    private static List<String> composeService(Path root, String service) throws IOException {
        List<String> lines = read(root.resolve("compose.yaml")).lines().toList();
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).equals("  " + service + ":")) {
                start = i;
                break;
            }
        }
        assertThat(start).as("compose.yaml 에 %s 서비스가 있어야 한다", service).isNotNegative();
        List<String> block = new ArrayList<>();
        for (int i = start + 1; i < lines.size(); i++) {
            if (SERVICE_START.matcher(lines.get(i)).matches()) {
                break;
            }
            block.add(lines.get(i));
        }
        return block;
    }

    private static boolean reachable(String name, Set<String> keys, String rawYaml) {
        if (rawYaml.contains("${" + name + ":")) {
            return true;
        }
        if (keys.contains(name)) {
            return true;
        }
        // relaxed binding 은 점을 밑줄로만 바꾼다. 하이픈이 있는 키는 이 비교에서 빠진다.
        return keys.contains(name.toLowerCase().replace('_', '.'));
    }

    @Test
    void composeApplicationForwardsAccountMailOverridesWithNonblankFallback() throws IOException {
        List<String> block = composeService(repoRoot(), "application");

        assertThat(block)
                .as("전용 메일 URL override와 public URL fallback이 컨테이너에 전달돼야 한다")
                .anyMatch(line -> line.matches("^ {6}ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL: "
                        + "\\$\\{ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL:-\\$\\{ATLAS_PUBLIC_BASE_URL:-http://127\\.0\\.0\\.1:18080}}.*$"));
        assertThat(block)
                .as("빈 발신 주소도 기본값으로 fallback돼야 한다")
                .anyMatch(line -> line.matches("^ {6}ATLAS_ACCOUNT_MAIL_FROM: \\$\\{ATLAS_ACCOUNT_MAIL_FROM:-no-reply@localhost}.*$"));
    }

    @Test
    void composeApplicationEnvironmentReachesConfiguration() throws IOException {
        Path root = repoRoot();
        Set<String> keys = codeKeys(root);
        String rawYaml = yamlDeclarations(root, keys);

        List<String> violations = new ArrayList<>();
        for (String line : composeService(root, "application")) {
            Matcher matcher = APP_ENV_LINE.matcher(line);
            if (!matcher.matches()) {
                continue;
            }
            String name = matcher.group(1);
            if (name.startsWith("SPRING_") || name.startsWith("MANAGEMENT_")) {
                continue; // Spring Boot 표준 키
            }
            if (!reachable(name, keys, rawYaml)) {
                violations.add(name);
            }
        }
        assertThat(violations)
                .as("compose application 환경 변수가 설정 키에 닿지 않는다. application.yml 에 ${KEY:기본값} 매핑을 추가하거나 "
                        + "하이픈 없는 키로 바꿔야 한다: %s", violations)
                .isEmpty();
    }

    @Test
    void profileFilesDoNotRepeatBaseKeys() throws IOException {
        Path root = repoRoot();
        Set<String> base = yamlKeys(baseApplicationYaml(root));
        List<String> duplicates = new ArrayList<>();
        for (Path file : moduleFiles(root, "src/main/resources", ".yml")) {
            String name = file.getFileName().toString();
            if (!name.startsWith("application-")) {
                continue;
            }
            for (String key : yamlKeys(file)) {
                if (base.contains(key)) {
                    duplicates.add(name + ": " + key);
                }
            }
        }
        assertThat(duplicates)
                .as("profile 파일이 base application.yml 과 같은 키를 다시 선언한다. 값이 같아도 한 곳에만 둔다: %s", duplicates)
                .isEmpty();
    }

    @Test
    void envExampleKeysReachConfigurationOrCompose() throws IOException {
        Path root = repoRoot();
        Set<String> keys = codeKeys(root);
        String rawYaml = yamlDeclarations(root, keys);
        String compose = read(root.resolve("compose.yaml"));

        List<String> violations = new ArrayList<>();
        Matcher matcher = ENV_EXAMPLE_KEY.matcher(read(root.resolve(".env.example")));
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!name.startsWith("ATLAS_") && !name.startsWith("PAYPAL_") && !name.startsWith("BOK_")) {
                continue; // 프레임워크/하네스 전용 키
            }
            if (!reachable(name, keys, rawYaml) && !compose.contains("${" + name + ":")) {
                violations.add(name);
            }
        }
        assertThat(violations)
                .as(".env.example 이 문서화한 환경 변수가 설정에 닿지 않는다: %s", violations)
                .isEmpty();
    }


    @Nested
    static class AccountNotificationDefaultsTest {

        @Test
        void productionApplicationYmlEnablesTheNotificationOutboxByDefault() throws Exception {
            StandardEnvironment environment = new StandardEnvironment();
            environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            for (PropertySource<?> source : new YamlPropertySourceLoader()
                    .load("production", new FileSystemResource("src/main/resources/application.yml"))) {
                environment.getPropertySources().addLast(source);
            }

            assertThat(environment.getProperty("atlas.account.notification.outbox.enabled", Boolean.class)).isTrue();
        }

    }

}
