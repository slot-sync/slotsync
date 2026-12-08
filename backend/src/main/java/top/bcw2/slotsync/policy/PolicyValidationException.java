package top.bcw2.slotsync.policy;

/// 策略校验失败（policy-spec-v1.md §3）：控制面映射为 `400 invalid_request`。
public class PolicyValidationException extends RuntimeException {

    public PolicyValidationException(String message) {
        super(message);
    }
}
