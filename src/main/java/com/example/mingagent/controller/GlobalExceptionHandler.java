package com.example.mingagent.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * 全局异常处理器。
 *
 * <p>将业务异常转换为统一的 JSON 错误响应，避免向用户暴露内部堆栈信息。</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 业务日志器 */
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 处理业务异常（IllegalStateException）。
     *
     * @param e 异常对象
     * @return 统一格式的错误响应，状态码 500
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> handleIllegalState(IllegalStateException e) {
        log.error("业务处理失败: {}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "系统繁忙，请重试。"));
    }

    /**
     * 处理所有未捕获的异常。
     *
     * @param e 异常对象
     * @return 统一格式的错误响应，状态码 500
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleGeneric(Exception e) {
        log.error("系统异常: {}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "系统繁忙，请重试。"));
    }
}
