package top.bcw2.slotsync.cp;

import top.bcw2.slotsync.common.ApiError;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/// 控制面统一错误体（control-plane-v1.md §5）。
///
/// 只作用于 cp 包，OAuth 端点仍由 SAS 的 RFC 错误形态处理；
/// 业务异常带状态码，反序列化失败统一 400 `invalid_request`。
@RestControllerAdvice(basePackages = "top.bcw2.slotsync.cp")
public class ApiExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiError> handle(ApiException ex) {
        return ResponseEntity.status(ex.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError(ex.code(), ex.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadable(HttpMessageNotReadableException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("invalid_request", "malformed JSON request body"));
    }

    /// query 参数类型不匹配（`?start=abc`）：Spring 默认回自己的错误体，
    /// 这里改回控制面统一错误体（control-plane-v1.md §5）。
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("invalid_request", "invalid value for parameter " + ex.getName()));
    }

    /// 必填 query 参数缺失。
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiError> handleMissingParameter(MissingServletRequestParameterException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("invalid_request", "missing parameter " + ex.getParameterName()));
    }
}