package com.finflow.studio.teamops;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.util.Map;

@RestControllerAdvice(basePackageClasses = TeamTaskController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class TeamRequestErrors {
    @ExceptionHandler({TaskWriteAdmission.Busy.class, org.springframework.transaction.CannotCreateTransactionException.class,
            org.springframework.jdbc.CannotGetJdbcConnectionException.class})
    ResponseEntity<Map<String,String>> unavailable() {
        return ResponseEntity.status(503).header("Retry-After","2").body(Map.of(
                "code","TEAM_BUSY","message","工作台繁忙，请稍后重试。重复提交时保留原请求编号。"));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, MissingServletRequestPartException.class})
    ResponseEntity<Map<String,String>> malformed() {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_REQUEST", "message", "请检查必填字段、时间和数据格式"));
    }
}
