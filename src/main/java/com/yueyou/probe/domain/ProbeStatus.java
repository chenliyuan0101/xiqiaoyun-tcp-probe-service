package com.yueyou.probe.domain;

/**
 * 单次 TCP 连接探测的结果状态。
 *
 * <p>约定：探测"不通"是正常业务结果，不是异常；调用方依据 {@link #CONNECTED} 之外的取值
 * 判断失败原因，无需依赖异常类型。
 */
public enum ProbeStatus {

    /** TCP 三次握手成功，目标端口可建立连接。 */
    CONNECTED,

    /** 目标主机可达，但对端主动拒绝了连接（端口未监听 / 被防火墙 REJECT）。 */
    REFUSED,

    /** 在超时时间内未完成握手。 */
    TIMEOUT,

    /** 无路由、网络不可达、连接被重置等在握手完成前出现的网络层失败。 */
    UNREACHABLE,

    /** 主机名无法解析为 IP 地址。 */
    DNS_FAILURE,

    /** 目标本身不可用：解析结果为空，或解析被安全策略拒绝。 */
    INVALID_TARGET
}
