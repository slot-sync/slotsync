package top.bcw2.slotsync.dp;

/// W1-A mock：所有 cid 视为存在（不做真实控制面查询）。
///
/// J2/W2 接入控制面库后，把本类替换为查 `slotsync_cp` 的真实实现即可。
public class MockCidChecker implements CidChecker {

    @Override
    public boolean exists(String userId, String cid) {
        return true;
    }
}
