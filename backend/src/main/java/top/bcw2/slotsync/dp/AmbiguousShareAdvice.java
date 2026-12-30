package top.bcw2.slotsync.dp;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import top.bcw2.slotsync.common.ApiError;

@RestControllerAdvice
public class AmbiguousShareAdvice {
    @ExceptionHandler(AmbiguousShareException.class)
    ResponseEntity<ApiError> ambiguous(AmbiguousShareException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ApiError("shared_cid_ambiguous", error.getMessage()));
    }
}
