package top.bcw2.slotsync.policy;

import java.util.List;

import top.bcw2.slotsync.common.PageResponse;
import top.bcw2.slotsync.storage.VersionMeta;

/// 历史版本列表响应体：`{"versions": [VersionMeta], "total": N}`（control-plane-v1.md §6）。
public class VersionListResponse extends PageResponse<VersionMeta> {

    public VersionListResponse(List<VersionMeta> items, long total) {
        super("versions", items, total);
    }
}
