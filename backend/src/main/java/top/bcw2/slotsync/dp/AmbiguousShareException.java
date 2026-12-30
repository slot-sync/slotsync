package top.bcw2.slotsync.dp;

/// More than one owner shared the same cid. The SDK must disambiguate with its
/// owner option (wire header X-SlotSync-Owner).
public class AmbiguousShareException extends RuntimeException {
    public AmbiguousShareException(String cid) {
        super("multiple owners share cid " + cid + "; set the owner option");
    }
}
