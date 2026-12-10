package com.spring.cloud.common.advice;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.common.exception.MyException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * 统一异常响应：业务异常使用自身状态码，未知异常统一 500。
 */
@Slf4j
@RestControllerAdvice
public class ResponseControllerAdvice extends ResponseEntityExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Result> handleApiException(ApiException exception) {
        log.warn("业务异常，code: {}, message: {}", exception.getCode(), exception.getMessage());
        Result body = Result.builder()
                .code(exception.getCode())
                .message(exception.getMessage())
                .build();
        return ResponseEntity.status(exception.getStatus()).body(body);
    }

    @ExceptionHandler(MyException.class)
    public ResponseEntity<Result> handleMyException(MyException exception) {
        log.error("业务处理失败", exception);
        Result body = Result.builder()
                .code(String.valueOf(HttpStatus.INTERNAL_SERVER_ERROR.value()))
                .message(exception.getMessage())
                .build();
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }
}
