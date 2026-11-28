package com.yueyou.probe.controller;

import com.yueyou.probe.service.ServerBusyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 统一错误响应：把"请求不合法"转成 {@code 400}，把"服务已满"转成 {@code 503}。
 *
 * <p>语义边界：
 * <ul>
 *   <li>探测失败不走这里——那是正常的业务结果（200 + status）；</li>
 *   <li>{@code 429} 也不走这里——限流发生在 Filter 层，在 DispatcherServlet 之外；</li>
 *   <li>服务端未知异常交给 Spring 默认处理，避免把堆栈细节泄露给调用方。</li>
 * </ul>
 *
 * <p>两个接口都是 {@code POST + JSON body}，所以这里只处理"请求体"相关的错误，
 * 不再处理 query 参数缺失/类型不匹配（那类分支已随 GET 一起移除）。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** 领域对象与参数校验抛出的 {@link IllegalArgumentException}，如端口越界、host 非法。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail onIllegalArgument(IllegalArgumentException e) {
        return badRequest(e.getMessage());
    }

    /** 请求体不是合法 JSON，或字段类型不匹配（如 {@code "port":"abc"}）。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail onUnreadableBody(HttpMessageNotReadableException e) {
        return badRequest("malformed JSON request body or invalid field type");
    }

    /**
     * 排队超时（或等待被中断）仍拿不到执行许可：返回 503，让调用方换实例或退避重试。
     *
     * <p>排队等了多久只写服务端日志（{@code ProbeServiceImpl}），响应里不暴露——
     * 调用方能做的动作都一样：换实例或按 {@code Retry-After} 退避。
     */
    @ExceptionHandler(ServerBusyException.class)
    public ResponseEntity<ProblemDetail> onServerBusy(ServerBusyException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
        problem.setTitle("Service Unavailable");
        problem.setProperty("maxInflight", e.maxInflight());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "1")
                .body(problem);
    }

    private static ProblemDetail badRequest(String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                detail == null || detail.isBlank() ? "invalid request" : detail);
        problem.setTitle("Bad Request");
        return problem;
    }
}
