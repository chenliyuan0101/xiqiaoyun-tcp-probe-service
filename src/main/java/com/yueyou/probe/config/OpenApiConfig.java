package com.yueyou.probe.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 文档元信息。
 *
 * <p>接口本身通过注解描述（{@code @Tag} / {@code @Operation} / record 字段），这里只补"整份文档"
 * 的标题、版本与说明——接口文档页顶部展示的就是这些内容。
 *
 * <p>访问地址：
 * <ul>
 *   <li>OpenAPI JSON：{@code /v3/api-docs}（Knife4j 通过 {@code /v3/api-docs/swagger-config} 找到它）</li>
 *   <li>接口文档界面（Knife4j）：{@code /doc.html}</li>
 * </ul>
 *
 * <p>Knife4j 只提供一个静态页面（`knife4j-openapi3-ui`），文档内容仍由 springdoc 生成；
 * 所以要保留 springdoc 的 ui 模块，否则 Knife4j 拿不到 `swagger-config` 会显示空列表。
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI probeServiceOpenApi() {
        return new OpenAPI().info(new Info()
                .title("TCP 连接探测服务")
                .version("v1")
                .description("""
                        单次与批量 TCP 连通性探测。

                        **状态码约定**：探测不通是正常业务结果（200 + status），
                        400 = 请求非法、429 = 频率超限、503 = 服务并发已满。
                        字段定义见 docs/data-model.md。"""));
    }
}
