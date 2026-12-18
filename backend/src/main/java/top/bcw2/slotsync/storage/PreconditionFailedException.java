package top.bcw2.slotsync.storage;

/// 写/删前提不满足（issue #68）：由数据面入口映射为 HTTP `412`。
///
/// 在存储事务内抛出，事务随之回滚，因此条件失败不会留下任何部分写入。
public class PreconditionFailedException extends RuntimeException {

    public PreconditionFailedException() {
        super("precondition failed");
    }
}
