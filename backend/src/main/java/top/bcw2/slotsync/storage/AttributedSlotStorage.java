package top.bcw2.slotsync.storage;

/// Optional storage capability used by shared writes. The actor can differ from
/// the namespace owner and is persisted atomically with the new version.
public interface AttributedSlotStorage extends SlotStorage {
    VersionRef put(String userId, String cid, String sid, byte[] content,
            WritePrecondition precondition, String actorId);
}
