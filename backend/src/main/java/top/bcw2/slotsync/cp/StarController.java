package top.bcw2.slotsync.cp;

import java.util.List;
import java.util.Optional;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.StoredVersion;

/// 星形依赖查看与删除（issue #18，WebUI 用）。
///
/// - `GET .../versions/{v}/star`：`{"base": <checkpoint>, "patches": [<delta>...]}`。
/// - `DELETE .../versions/{v}?recursion=true`：删整颗星，**先删 delta、最后删 checkpoint**，
///   任何瞬间都没有悬空引用；`recursion=false` 只删这一个版本。
@RestController
@RequestMapping("/cp/v1/clients/{cid}/slots/{sid}/versions")
public class StarController {

    private final SlotStorage storage;

    public StarController(SlotStorage storage) {
        this.storage = storage;
    }

    @GetMapping("/{v}/star")
    public ResponseEntity<?> star(@PathVariable String cid, @PathVariable String sid, @PathVariable long v) {
        String user = AccountPrincipal.currentUserId();
        Optional<StoredVersion> stored = this.storage.storedVersion(user, cid, sid, v);
        if (stored.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        long base = stored.get().baseVersion() != null ? stored.get().baseVersion() : v;
        List<Long> patches = this.storage.patches(user, cid, sid, base);
        return ResponseEntity.ok(new StarResponse(base, patches));
    }

    @DeleteMapping("/{v}")
    public ResponseEntity<Void> delete(@PathVariable String cid, @PathVariable String sid, @PathVariable long v,
            @RequestParam(name = "recursion", defaultValue = "true") boolean recursion) {
        String user = AccountPrincipal.currentUserId();
        if (recursion) {
            Optional<StoredVersion> stored = this.storage.storedVersion(user, cid, sid, v);
            long base = stored.isPresent() && stored.get().baseVersion() != null
                    ? stored.get().baseVersion()
                    : v;
            // 先删 delta，最后删 checkpoint，任何瞬间都没有悬空引用。
            for (Long patch : this.storage.patches(user, cid, sid, base)) {
                this.storage.deleteVersion(user, cid, sid, patch);
            }
            this.storage.deleteVersion(user, cid, sid, base);
        } else {
            this.storage.deleteVersion(user, cid, sid, v);
        }
        return ResponseEntity.noContent().build();
    }

    /// `{"base": 7, "patches": [12, 15, 18]}`。
    public record StarResponse(long base, List<Long> patches) {
    }
}
