package top.bcw2.slotsync.storage;

/// 写入时控制面已经查不到该 cid（命名空间删除与写入并发）。
///
/// `SlotController` 在写之前已经查过一次控制面；这个异常只覆盖「检查之后、落库之前」
/// 命名空间被删掉的小窗口。控制面把它当成 `404 cid_not_found` 返回，而不是写进已删命名空间。
public class CidGoneException extends RuntimeException {

    public CidGoneException(String userId, String cid) {
        super("client namespace no longer exists: user=" + userId + " cid=" + cid);
    }
}
