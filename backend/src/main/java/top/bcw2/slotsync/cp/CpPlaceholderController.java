package top.bcw2.slotsync.cp;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.ApiError;

/// 2a 占位 controller：只证明 `/cp/v1/**` 路由可达，不写业务逻辑。
/// 认证通过后到达此处一律 501 + 统一错误体（路由存在、功能未实现）；
/// 无 session 在安全链就被 401 拦截（退出判据第 4 条），到不了这里。
/// W2 落真实端点（control-plane-v1.md）时删除本类。
@RestController
@RequestMapping("/cp/v1")
public class CpPlaceholderController {

    @RequestMapping("/**")
    public ResponseEntity<ApiError> placeholder() {
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED)
                .body(new ApiError("not_implemented", "cp endpoints land with W2"));
    }
}