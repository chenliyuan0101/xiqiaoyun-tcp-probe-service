package com.yueyou.probe.dto;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 批量探测请求体。
 *
 * <p>一个多目标的例子（4 个目标、超时 1500ms、批内并发 4）：
 *
 * <pre>
 * {
 *   "targets": [
 *     {"host": "www.baidu.com", "port": 443},
 *     {"host": "127.0.0.1", "port": 22},
 *     {"host": "10.0.0.1", "port": 3306},
 *     {"host": "example.com", "port": 8080}
 *   ],
 *   "timeoutMs": 1500,
 *   "concurrency": 4
 * }
 * </pre>
 *
 * <p>最简写法只需要 {@code targets}（其余走默认值）：
 *
 * <pre>
 * {"targets":[{"host":"www.baidu.com","port":443},{"host":"127.0.0.1","port":1}]}
 * </pre>
 *
 * <p>字段都可缺省：{@code timeoutMs} 缺省用服务端默认值，{@code concurrency} 缺省用批内默认并发。
 * 真正的合法性（host 字符集、端口范围、数量上限）在构造 {@code ProbeTarget} 时统一校验，
 * 这里只做"能不能构成一个请求"这一层判断。
 *
 * <p>类级 {@code example}（整份请求体）与字段级 {@code example}（{@code targets} 数组）刻意保持一致：
 * springdoc 在不同场景下可能优先取其中一个，内容不同会导致文档示例在多次构建间抖动。
 *
 * @param targets     目标列表，1–{@code probe.limits.max-targets-per-request}（默认 20）个，元素不可为 null
 * @param timeoutMs   单目标连接超时（毫秒）；{@code null} 用服务端默认 2000，超过 10000 截断
 * @param concurrency 批内并发度；{@code null} 用默认 8，实际取 {@code min(值, 目标数, 20)}
 */
@Schema(name = "BatchProbeRequest", description = "批量探测请求")
public record BatchProbeRequest(
        @ArraySchema(minItems = 1, maxItems = 20,
                arraySchema = @Schema(description = "目标列表，1–20 个（可配 probe.limits.max-targets-per-request）",
                        requiredMode = Schema.RequiredMode.REQUIRED))
        @Schema(example = """
                [
                  {"host": "www.baidu.com", "port": 443},
                  {"host": "127.0.0.1", "port": 22},
                  {"host": "10.0.0.1", "port": 3306},
                  {"host": "example.com", "port": 8080}
                ]""")
        List<Target> targets,

        @Schema(description = "单目标连接超时（毫秒）；缺省 2000，上限 10000", example = "1500")
        Integer timeoutMs,

        @Schema(description = "批内并发度；缺省 8，实际取 min(值, 目标数, 20)", example = "4")
        Integer concurrency) {

    /**
     * 单个目标；规则由领域对象 {@code ProbeTarget} 负责，这里保持纯数据。
     *
     * @param host 主机名或字面 IP
     * @param port 端口 1–65535
     */
    public record Target(
            @Schema(description = "主机名或字面 IP", example = "www.baidu.com")
            String host,

            @Schema(description = "端口，1–65535", example = "443")
            int port) {
    }
}
