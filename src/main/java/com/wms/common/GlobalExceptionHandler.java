package com.wms.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

/**
 * 全局异常处理器。
 *
 * <p>M10：把业务码映射为真实的 HTTP 状态（4xx/5xx），同时保留响应体 {@code Result.code}，
 * 前端与脚本仍可读 body.code。</p>
 *
 * <p>唯一例外：401（未登录 / token 失效）仍返回 HTTP 200 —— 前端 axios 拦截器在“成功分支”
 * 里根据 code=401 清理 token 并跳转登录，改成 HTTP 401 会落进错误分支、失去自动跳转。
 * 该取舍记录在 docs/evidence/M10-健壮性.md。</p>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 参数校验失败（@Valid / @Validated）
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<Result<Void>> handleValidException(BindException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining("；"));
        return ResponseEntity.badRequest().body(Result.fail(400, msg));
    }

    /**
     * 业务异常：按 code 映射 HTTP 状态；401 保持 200 兼容前端跳转
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result<Void>> handleBizException(BizException e) {
        log.warn("业务异常：{}", e.getMessage());
        // 未显式指定 code 的业务拒绝（未质检 / 搬运未完成 / 状态不可审核 …）本质是“当前状态冲突”，
        // HTTP 用 409 而不是 500，避免浏览器/监控把用户操作失败当成服务端故障。
        // body.code 仍保留原值（500），保证既有验收脚本按 code 断言的兼容性。
        HttpStatus status = e.getCode() == 500 ? HttpStatus.CONFLICT : httpStatusOf(e.getCode());
        return ResponseEntity.status(status).body(Result.fail(e.getCode(), e.getMessage()));
    }

    /**
     * 兜底异常：HTTP 500
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleException(Exception e) {
        log.error("系统异常", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Result.fail("系统异常，请联系管理员"));
    }

    private static HttpStatus httpStatusOf(int code) {
        if (code == 401) {
            return HttpStatus.OK; // 兼容前端 401 跳转逻辑（见类注释）
        }
        return switch (code) {
            case 400 -> HttpStatus.BAD_REQUEST;
            case 403 -> HttpStatus.FORBIDDEN;
            case 404 -> HttpStatus.NOT_FOUND;
            case 405 -> HttpStatus.METHOD_NOT_ALLOWED;
            case 409 -> HttpStatus.CONFLICT;
            case 429 -> HttpStatus.TOO_MANY_REQUESTS;
            default -> code >= 400 && code < 500
                    ? HttpStatus.valueOf(code)
                    : HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
