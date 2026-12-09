package com.atlas.crash;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/** 경계 라벨용 호출자 이름. production 클래스의 가장 가까운 두 메서드를 뽑는다. */
final class CrashStackLabel {
    private CrashStackLabel() { }

    static String callers() {
        return StackWalker.getInstance().walk(frames -> frames
                .filter(frame -> frame.getClassName().startsWith("com.atlas.")
                        && !frame.getClassName().startsWith("com.atlas.crash.")
                        && !frame.getClassName().contains("$$")
                        && !frame.getClassName().contains("IntegrationTest"))
                .map(frame -> simple(frame.getClassName()) + "." + method(frame.getMethodName()))
                .collect(Collectors.toCollection(LinkedHashSet::new))
                .stream().limit(2).collect(Collectors.joining(" <- ")));
    }

    private static String simple(String className) {
        String name = className.substring(className.lastIndexOf('.') + 1);
        int inner = name.indexOf('$');
        return inner < 0 ? name : name.substring(0, inner);
    }

    private static String method(String name) {
        if (name.startsWith("lambda$")) {
            String rest = name.substring("lambda$".length());
            return rest.substring(0, rest.indexOf('$'));
        }
        return name;
    }
}
