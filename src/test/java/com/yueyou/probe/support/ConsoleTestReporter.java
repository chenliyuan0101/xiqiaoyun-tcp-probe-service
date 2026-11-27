package com.yueyou.probe.support;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * 在控制台逐条打印每个测试用例的结果（分类 + PASS/SKIP/FAIL + 耗时），并在末尾给出按分类的汇总。
 *
 * <p>通过 {@code META-INF/services/org.junit.platform.launcher.TestExecutionListener} 自动注册，
 * 只存在于 test 作用域，不影响交付代码与生产行为。
 */
public final class ConsoleTestReporter implements TestExecutionListener {

    private static final String UNTAGGED = "-";

    private final Map<String, Long> startedAt = new ConcurrentHashMap<>();
    private final Map<String, Integer> executedByTag = new TreeMap<>();
    private int passed;
    private int skipped;
    private int failed;
    private long suiteStartedAt;

    @Override
    public void testPlanExecutionStarted(TestPlan testPlan) {
        suiteStartedAt = System.nanoTime();
        System.out.println("[TEST] ------------------------------------------------------------------");
    }

    @Override
    public void executionStarted(TestIdentifier identifier) {
        if (identifier.isTest()) {
            startedAt.put(identifier.getUniqueId(), System.nanoTime());
        }
    }

    @Override
    public void executionFinished(TestIdentifier identifier, TestExecutionResult result) {
        if (!identifier.isTest()) {
            return;
        }
        Long started = startedAt.remove(identifier.getUniqueId());
        long millis = started == null ? 0L : (System.nanoTime() - started) / 1_000_000L;

        String status = switch (result.getStatus()) {
            case SUCCESSFUL -> {
                passed++;
                yield "PASS";
            }
            case ABORTED -> {
                skipped++;
                yield "SKIP";
            }
            case FAILED -> {
                failed++;
                yield "FAIL";
            }
        };

        String tag = tagOf(identifier);
        executedByTag.merge(tag, 1, Integer::sum);
        System.out.printf("[TEST] %-4s %-12s %6dms  %s%n", status, tag, millis, describe(identifier));
        result.getThrowable().ifPresent(t ->
                System.out.printf("[TEST]      └─ %s: %s%n", t.getClass().getSimpleName(), t.getMessage()));
    }

    @Override
    public void testPlanExecutionFinished(TestPlan testPlan) {
        long totalMillis = (System.nanoTime() - suiteStartedAt) / 1_000_000L;
        System.out.printf("[TEST] 汇总：通过 %d / 跳过 %d / 失败 %d，耗时 %.2fs%n",
                passed, skipped, failed, totalMillis / 1000.0);
        if (!executedByTag.isEmpty()) {
            System.out.println("[TEST] 分类：" + executedByTag.entrySet().stream()
                    .map(entry -> entry.getKey() + " " + entry.getValue())
                    .collect(Collectors.joining("，")));
        }
        System.out.println("[TEST] ------------------------------------------------------------------");
    }

    private static String tagOf(TestIdentifier identifier) {
        if (identifier.getTags().isEmpty()) {
            return UNTAGGED;
        }
        return identifier.getTags().stream()
                .map(tag -> tag.getName())
                .sorted()
                .collect(Collectors.joining("+"));
    }

    private static String describe(TestIdentifier identifier) {
        return identifier.getSource()
                .filter(MethodSource.class::isInstance)
                .map(MethodSource.class::cast)
                .map(source -> shortName(source.getClassName()) + "." + source.getMethodName())
                .orElse(identifier.getDisplayName());
    }

    private static String shortName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }
}
