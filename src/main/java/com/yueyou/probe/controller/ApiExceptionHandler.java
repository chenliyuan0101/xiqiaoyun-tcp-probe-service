package com.yueyou.probe.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 统一把"请求不合法"转换成 RFC 9457 {@link ProblemDetail}。
 *
 * <p>只处理 4xx 语义的输入错误；探测失败不走这里——那是正常的业务结果（200 + status）。
 * 服务端自身异常交给 Spring 默认处理，避免把堆栈细节泄露给调用方。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** 领域对象与参数校验抛出的 {@link IllegalArgumentException}，如端口越界、host 非法。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail onIllegalArgument(IllegalArgumentException e) {
        return badRequest(e.getMessage());
    }

    /** 缺少必填参数，或参数类型不对（如 port=abc）。 */
    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    public ProblemDetail onBadParameter(Exception e) {
        return badRequest(e.getMessage());
    }

    private static ProblemDetail badRequest(String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                detail == null || detail.isBlank() ? "invalid request" : detail);
        problem.setTitle("Bad Request");
        return problem;
    }
}
