package com.yueyou.probe.service.impl;

import java.io.IOException;
import java.net.Socket;

/**
 * 创建未连接的 {@link Socket} 的接缝（seam）。
 *
 * <p>存在的唯一目的是可测性：默认实现就是 {@code Socket::new}，生产行为不变；
 * 测试可以注入一个返回受控 socket 的工厂，从而在不碰网络的前提下覆盖
 * "拒绝 / 超时 / 不可达 / 资源释放"这些分支。
 *
 * <p>包内可见，不对外暴露 API。
 */
@FunctionalInterface
interface SocketFactory {

    Socket create() throws IOException;
}
