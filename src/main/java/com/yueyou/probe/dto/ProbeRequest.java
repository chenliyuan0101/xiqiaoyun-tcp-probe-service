package com.yueyou.probe.dto;

import com.yueyou.probe.domain.ProbeTarget;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 单次探测的请求模型：把散落在方法签名上的参数收进一个对象。
 *
 * <pre>
 * POST /api/v1/probe
 * {"host":"www.baidu.com","port":443,"timeoutMs":2000}
 * </pre>
 *
 * <p>字段用包装类型而不是基本类型，是为了区分"没传"和"传了 0"：
 * {@code port=null} 表示必填参数缺失，{@code port=0} 会被领域对象按越界拒绝，
 * 两者都应返回 400，但错误信息不同，便于调用方定位。
 *
 * @param host      主机名或字面 IP，规则见 {@link ProbeTarget}
 * @param port      端口 1–65535；必填
 * @param timeoutMs 单目标超时（毫秒）；可缺省，由 {@code ProbeTimeouts} 决定默认值与上限
 */
public record ProbeRequest(
        @Schema(description = "主机名或字面 IP；IPv6 可用 [::1] 或 ::1", example = "www.baidu.com")
        String host,

        @Schema(description = "端口，1–65535", example = "443", requiredMode = Schema.RequiredMode.REQUIRED)
        Integer port,

        @Schema(description = "单目标连接超时（毫秒）；缺省 2000，上限 10000，超出截断", example = "2000")
        Integer timeoutMs) {

    /**
     * 转成领域对象，顺带完成校验。
     *
     * @throws IllegalArgumentException 缺少端口或目标非法（controller 会映射成 400）
     */
    public ProbeTarget toTarget() {
        if (port == null) {
            throw new IllegalArgumentException("port is required");
        }
        return new ProbeTarget(host, port);
    }
}
