package top.bcw2.slotsync.dp;

import java.util.List;

import top.bcw2.slotsync.common.PageResponse;
import top.bcw2.slotsync.storage.SlotMeta;

/// `GET /dp/v1/clients/{cid}/slots` 响应体：`{"slots": [SlotMeta], "total": N}`。
public class SlotListResponse extends PageResponse<SlotMeta> {

    public SlotListResponse(List<SlotMeta> items, long total) {
        super("slots", items, total);
    }
}
