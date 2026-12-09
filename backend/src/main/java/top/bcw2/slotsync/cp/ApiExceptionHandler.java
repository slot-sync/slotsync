package top.bcw2.slotsync.cp;

import top.bcw2.slotsync.common.ApiError;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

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
}