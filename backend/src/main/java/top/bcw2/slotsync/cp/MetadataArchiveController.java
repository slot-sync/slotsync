package top.bcw2.slotsync.cp;

import java.time.Instant;
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.common.Timestamps;
import top.bcw2.slotsync.metadata.ArchivedMetadataRecord;
import top.bcw2.slotsync.metadata.MetadataArchiveService;

/// 已由 GC 物理删除的 slot 元数据查询（control-plane 读端点，session 认证）。
@RestController
@RequestMapping("/cp/v1/clients/{cid}/slots/{sid}/metadata-archive")
public class MetadataArchiveController {

    private final MetadataArchiveService archive;

    public MetadataArchiveController(MetadataArchiveService archive) {
        this.archive = archive;
    }

    @GetMapping
    public ResponseEntity<?> list(@PathVariable String cid, @PathVariable String sid,
            @RequestParam(value = "before", required = false) String before,
            @RequestParam(value = "limit", required = false) Integer limit) {
        Instant cutoff;
        try {
            cutoff = before == null || before.isBlank() ? null : Timestamps.parse(before);
        } catch (RuntimeException ex) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "invalid before timestamp"));
        }
        if (limit != null && (limit < 1 || limit > 200)) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "limit must be between 1 and 200"));
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String user = auth == null ? "anonymous" : auth.getName();
        List<ArchivedMetadataRecord> records = archive.findArchived(user, cid, sid, cutoff, limit);
        List<ArchivedMetadataItem> items = records.stream().map(ArchivedMetadataItem::from).toList();
        return ResponseEntity.ok(new ArchiveListResponse(items, items.size()));
    }

    public record ArchivedMetadataItem(String archivedAt, String userId, String cid, String sid,
            long version, long incarnation, long size, String updatedAt) {
        static ArchivedMetadataItem from(ArchivedMetadataRecord record) {
            var meta = record.metadata();
            return new ArchivedMetadataItem(
                    Timestamps.format(record.archivedAt()),
                    meta.userId(), meta.cid(), meta.sid(), meta.version(), meta.incarnation(),
                    meta.size(), Timestamps.format(meta.updatedAt()));
        }
    }

    public record ArchiveListResponse(List<ArchivedMetadataItem> items, int total) {
    }
}
