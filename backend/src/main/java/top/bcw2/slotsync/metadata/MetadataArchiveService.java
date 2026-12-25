package top.bcw2.slotsync.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import top.bcw2.slotsync.config.MetadataArchiveProperties;

/// GC 删除的 slot 元数据归档：热日志、月度 7z 冷归档、流式查询与生命周期清理。
///
/// 这不是周期性的活跃数据快照：只有 [top.bcw2.slotsync.gc.LivenessGc] 在提交数据库删除后
/// 通过 outbox 调用 [recordDeletion] / [purgeIdentity]；归档 I/O 不进入 GC 事务。
///
/// 目录布局（根目录 `slotsync.metadata-archive.directory`，时间边界一律 UTC）：
///
/// ```text
/// hot/YYYY-MM/YYYY-MM-DD.bin     当天的删除事件日志（基准为当天 00:00 UTC）
/// cold/YYYY-MM.7z                整月合并日志（唯一条目 YYYY-MM.bin）
/// work/                          合并/压缩/过滤临时文件
/// cache/YYYY-MM.bin(+.fingerprint) 冷归档解压缓存，指纹是归档大小+CRC32C
/// ```
///
/// 所有会修改文件的入口持有 JVM 锁 + 跨进程文件锁；查询不持有这两把写锁，
/// 冷缓存解压只用独立的 `cacheLock` 串行化，因此归档压缩不会阻塞读路径。
@Service
public class MetadataArchiveService {

    private static final Logger log = LoggerFactory.getLogger(MetadataArchiveService.class);

    private static final Pattern MONTH_NAME = Pattern.compile("^(\\d{4})-(\\d{2})$");
    private static final Pattern DAY_FILE_NAME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}\\.bin$");
    private static final Pattern CACHE_FILE_NAME = Pattern.compile("^\\d{4}-\\d{2}\\.bin$");
    private static final String LOCK_FILE = ".archive.lock";
    private static final int DEFAULT_QUERY_LIMIT = 50;

    public enum Tier {
        HOT,
        COLD,
        ABSENT
    }

    private final MetadataSnapshotSource source;
    private final Clock clock;
    private final SevenZipArchiver archiver;
    private final MetadataArchiveProperties properties;
    private final int coldCacheMonths;
    private final Path root;
    private final Path hotRoot;
    private final Path coldRoot;
    private final Path workRoot;
    private final Path cacheRoot;
    private final ReentrantLock archiveLock = new ReentrantLock();
    private final Object cacheLock = new Object();

    private MetadataJournalWriter currentWriter;
    private LocalDate currentWriterDay;

    @Autowired
    public MetadataArchiveService(MetadataSnapshotSource source, MetadataArchiveProperties properties) {
        this(source, properties, Clock.systemUTC(), new SevenZipArchiver(properties));
    }

    public MetadataArchiveService(MetadataSnapshotSource source, MetadataArchiveProperties properties,
            Clock clock, SevenZipArchiver archiver) {
        this.source = Objects.requireNonNull(source, "source");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.archiver = Objects.requireNonNull(archiver, "archiver");
        this.properties = Objects.requireNonNull(properties, "properties");
        String directory = properties.getDirectory();
        if (directory == null || directory.isBlank()) {
            throw new IllegalArgumentException("slotsync.metadata-archive.directory must not be blank");
        }
        this.root = Path.of(directory).toAbsolutePath().normalize();
        this.hotRoot = root.resolve("hot");
        this.coldRoot = root.resolve("cold");
        this.workRoot = root.resolve("work");
        this.cacheRoot = root.resolve("cache");
        this.coldCacheMonths = Math.max(1, properties.getColdCacheMonths());
    }

    /// 启动自检：启用归档时要求 7z 可用且根目录可创建。
    public boolean isEnabled() {
        return properties.isEnabled();
    }

    public void verifyReady() {
        archiver.verifyAvailable();
        try {
            Files.createDirectories(root);
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to create root " + root, ex);
        }
    }

    /// 读取一个 incarnation 当前的 slot 元数据（供 GC 在事务内放入 outbox）。
    ///
    /// 只查数据库，不做任何文件 I/O。
    public List<ArchivedSlotMetadata> captureIncarnation(long incarnationId) {
        return source.captureIncarnation(incarnationId);
    }

    /// 归档时钟的当前时间；GC 用同一时间生成 outbox 事件，重试时保持 archivedAt 稳定。
    public Instant now() {
        return clock.instant();
    }

    /// 兼容旧调用：在调用线程里读取元数据并立即写归档。
    ///
    /// GC 不再在数据库事务内调用它，否则事务回滚会留下幽灵删除记录。
    public void archiveIncarnation(long incarnationId) {
        List<ArchivedSlotMetadata> slots = source.captureIncarnation(incarnationId);
        if (slots.isEmpty()) {
            return;
        }
        recordDeletion(slots);
    }

    /// 追加一条删除事件批次到当天热日志。线程安全；返回归档时间。
    public Instant recordDeletion(List<ArchivedSlotMetadata> slots) {
        return recordDeletion(slots, clock.instant());
    }

    /// 按指定归档时间追加一条删除事件；GC 重放 outbox 时使用稳定的 archivedAt。
    public Instant recordDeletion(List<ArchivedSlotMetadata> slots, Instant archivedAt) {
        Objects.requireNonNull(slots, "slots");
        Objects.requireNonNull(archivedAt, "archivedAt");
        if (slots.isEmpty()) {
            return archivedAt;
        }
        List<ArchivedSlotMetadata> ordered = new ArrayList<>(slots);
        ordered.sort(MetadataSnapshot.SLOT_ORDER);
        List<ArchivedSlotMetadata> immutable = List.copyOf(ordered);
        return withArchiveLock(() -> {
            LocalDate day = LocalDate.ofInstant(archivedAt, ZoneOffset.UTC);
            ensureWriter(day);
            try {
                currentWriter.append(archivedAt.toEpochMilli(), immutable);
            } catch (IOException ex) {
                // 丢弃可能只写了一半的 writer；下次打开时会校验并截断残片。
                closeCurrentWriter();
                throw new UncheckedIOException("metadata archive: unable to append deletion", ex);
            }
            return archivedAt;
        });
    }

    private void ensureWriter(LocalDate day) {
        if (currentWriter != null && day.equals(currentWriterDay)) {
            return;
        }
        closeCurrentWriter();
        Path dayFile = dayFile(day);
        long baseEpochMillis = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        try {
            currentWriter = MetadataJournalWriter.openForAppend(dayFile, baseEpochMillis);
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to open day file " + dayFile, ex);
        }
        currentWriterDay = day;
    }

    /// 查询某身份被归档的删除事件，按时间倒序返回；`before` 包含边界，`limit` 上限 200。
    public List<ArchivedMetadataRecord> findArchived(String userId, String cid, String sid,
            Instant before, Integer limit) {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(cid, "cid");
        Objects.requireNonNull(sid, "sid");
        Instant cutoff = before == null ? clock.instant() : before;
        int max = limit == null ? DEFAULT_QUERY_LIMIT : limit;
        if (max < 1 || max > 200) {
            throw new IllegalArgumentException("limit must be between 1 and 200");
        }
        long cutoffMillis = cutoff.toEpochMilli();
        PriorityQueue<ArchivedMetadataRecord> latest = new PriorityQueue<>(
                Comparator.comparing((ArchivedMetadataRecord r) -> r.archivedAt()));
        Set<ArchivedMetadataRecord> seen = new HashSet<>();

        List<YearMonth> months = availableMonths();
        months.sort(Comparator.reverseOrder());
        for (YearMonth month : months) {
            if (monthStartMillis(month) > cutoffMillis) {
                continue;
            }
            List<Path> sources = new ArrayList<>();
            List<Path> dayFiles = new ArrayList<>(listHotDayFiles(month));
            dayFiles.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
            for (Path dayFile : dayFiles) {
                sources.add(dayFile);
            }
            if (Files.isRegularFile(coldArchivePath(month))) {
                try {
                    sources.add(coldMergedFile(month));
                } catch (RuntimeException ex) {
                    // 并发 finalize/prune 可能删掉刚列出的冷归档或缓存文件；跳过而不是让查询失败。
                    if (Files.isRegularFile(coldArchivePath(month)) && !isMissingFile(ex)) {
                        throw ex;
                    }
                }
            }
            for (Path file : sources) {
                boolean allowIncompleteTail = !file.equals(cacheFile(month));
                try {
                    MetadataJournalFormat.scan(file, allowIncompleteTail, sample -> {
                        if (sample.sampledAtMillis() > cutoffMillis) {
                            return;
                        }
                        Instant archivedAt = Instant.ofEpochMilli(sample.sampledAtMillis());
                        for (ArchivedSlotMetadata slot : sample.slots()) {
                            if (slot.userId().equals(userId) && slot.cid().equals(cid)
                                    && slot.sid().equals(sid)) {
                                ArchivedMetadataRecord record = new ArchivedMetadataRecord(archivedAt, slot);
                                if (seen.add(record)) {
                                    latest.add(record);
                                    if (latest.size() > max) {
                                        ArchivedMetadataRecord dropped = latest.poll();
                                        if (dropped != null) {
                                            seen.remove(dropped);
                                        }
                                    }
                                }
                            }
                        }
                    });
                } catch (UncheckedIOException ex) {
                    if (!isMissingFile(ex)) {
                        throw ex;
                    }
                }
            }
        }
        List<ArchivedMetadataRecord> result = new ArrayList<>(latest);
        result.sort(Comparator.comparing(ArchivedMetadataRecord::archivedAt).reversed());
        return List.copyOf(result);
    }

    /// 归档所有早于当前 UTC 月份的未归档热月份，返回归档的月份数。
    public int finalizeCompletedMonths() {
        return finalizeCompletedMonths(clock.instant());
    }

    /// 归档所有早于 `now` 所在 UTC 月份的未归档热月份；单个月份失败不影响其它月份。
    public int finalizeCompletedMonths(Instant now) {
        return withArchiveLock(() -> {
            YearMonth currentMonth = YearMonth.from(now.atOffset(ZoneOffset.UTC));
            int finalized = 0;
            for (YearMonth month : listHotMonths()) {
                if (month.isBefore(currentMonth)) {
                    try {
                        finalizeMonthLocked(month);
                        finalized++;
                    } catch (RuntimeException ex) {
                        log.warn("metadata archive: finalize {} failed: {}", month, ex.toString());
                    }
                }
            }
            return finalized;
        });
    }

    /// 归档单个月份；没有热日志时直接返回（幂等）。
    public void finalizeMonth(YearMonth month) {
        withArchiveLock(() -> {
            finalizeMonthLocked(month);
            return null;
        });
    }

    private void finalizeMonthLocked(YearMonth month) {
        List<Path> dayFiles = listHotDayFiles(month);
        if (dayFiles.isEmpty()) {
            return;
        }
        if (currentWriter != null && currentWriterDay != null
                && YearMonth.from(currentWriterDay).equals(month)) {
            closeCurrentWriter();
        }

        Path merged = workRoot.resolve(month + ".bin");
        Path tmpArchive = workRoot.resolve(month + ".7z.tmp");
        Path coldArchive = coldArchivePath(month);
        boolean archiveInstalled = false;
        try {
            Files.createDirectories(workRoot);
            Files.createDirectories(coldRoot);
            Files.deleteIfExists(merged);

            List<MetadataJournalFormat.Sample> samples = new ArrayList<>();
            if (Files.isRegularFile(coldArchive)) {
                Path existing = coldMergedFile(month);
                MetadataJournalFormat.scan(existing, false, samples::add);
            }
            for (Path dayFile : dayFiles) {
                MetadataJournalFormat.scan(dayFile, true, samples::add);
            }
            samples.sort(Comparator.comparingLong(MetadataJournalFormat.Sample::sampledAtMillis));
            Set<MetadataJournalFormat.Sample> seen = new HashSet<>();
            try (MetadataJournalWriter writer = MetadataJournalWriter.create(merged, monthStartMillis(month))) {
                for (MetadataJournalFormat.Sample sample : samples) {
                    if (seen.add(sample)) {
                        writer.append(sample.sampledAtMillis(), sample.slots());
                    }
                }
            }
            Files.deleteIfExists(tmpArchive);
            archiver.compress(merged, tmpArchive);
            moveReplacing(tmpArchive, coldArchive);
            archiveInstalled = true;
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: finalize " + month + " failed", ex);
        } finally {
            try {
                Files.deleteIfExists(merged);
            } catch (IOException ex) {
                log.warn("metadata archive: unable to delete work file {}: {}", merged, ex.toString());
            }
            if (!archiveInstalled) {
                try {
                    Files.deleteIfExists(tmpArchive);
                } catch (IOException ex) {
                    log.warn("metadata archive: unable to delete temp archive {}: {}", tmpArchive, ex.toString());
                }
            }
        }

        for (Path dayFile : dayFiles) {
            try {
                Files.deleteIfExists(dayFile);
            } catch (IOException ex) {
                log.warn("metadata archive: unable to delete hot day file {}: {}", dayFile, ex.toString());
            }
        }
        try {
            Files.deleteIfExists(hotMonthDirectory(month));
        } catch (DirectoryNotEmptyException ignored) {
            // 还有新写入的日文件，保留目录。
        } catch (IOException ex) {
            log.warn("metadata archive: unable to delete hot month directory: {}", ex.toString());
        }
        invalidateCache(month);
        pruneCache(month);
        log.info("metadata archive: finalized {} ({} day segment(s))", month, dayFiles.size());
    }

    public Tier tierOf(YearMonth month) {
        if (!listHotDayFiles(month).isEmpty()) {
            return Tier.HOT;
        }
        if (Files.isRegularFile(coldArchivePath(month))) {
            return Tier.COLD;
        }
        return Tier.ABSENT;
    }

    /// 删除某个身份的所有归档记录（账号/cid 删除合规要求）；返回是否改写了任何文件。
    public boolean purgeIdentity(String userId, String cid) {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(cid, "cid");
        // 归档从未启用/从未写入时不创建根目录或锁文件。
        if (!Files.isDirectory(root)) {
            return false;
        }
        Predicate<ArchivedSlotMetadata> remove = slot -> slot.userId().equals(userId)
                && slot.cid().equals(cid);
        return withArchiveLock(() -> {
            closeCurrentWriter();
            boolean changed = false;
            for (YearMonth month : availableMonths()) {
                for (Path dayFile : listHotDayFiles(month)) {
                    Path temp = workRoot.resolve(dayFile.getFileName() + ".purge");
                    try {
                        FilterResult result = filterFile(dayFile, remove, temp);
                        if (result.changed()) {
                            changed = true;
                            if (result.records() == 0) {
                                Files.deleteIfExists(dayFile);
                            } else {
                                moveReplacing(temp, dayFile);
                            }
                        }
                    } catch (IOException ex) {
                        throw new UncheckedIOException("metadata archive: purge hot file " + dayFile + " failed", ex);
                    } finally {
                        try {
                            Files.deleteIfExists(temp);
                        } catch (IOException ex) {
                            log.warn("metadata archive: unable to delete purge temp {}: {}",
                                    temp, ex.toString());
                        }
                    }
                }
                Path archive = coldArchivePath(month);
                if (Files.isRegularFile(archive)) {
                    if (purgeColdMonth(month, remove)) {
                        changed = true;
                    }
                }
            }
            return changed;
        });
    }

    private boolean purgeColdMonth(YearMonth month, Predicate<ArchivedSlotMetadata> remove) {
        Path archive = coldArchivePath(month);
        // 条目名必须保持 YYYY-MM.bin：7z 解压冷归档时按这个条目名查找。
        Path filtered = workRoot.resolve(month + ".bin");
        Path tmpArchive = workRoot.resolve(month + ".purge.7z.tmp");
        try {
            Files.createDirectories(workRoot);
            Path source = coldMergedFile(month);
            FilterResult result = filterFile(source, remove, filtered);
            if (!result.changed()) {
                Files.deleteIfExists(filtered);
                return false;
            }
            if (result.records() == 0) {
                Files.deleteIfExists(filtered);
                Files.deleteIfExists(archive);
            } else {
                Files.deleteIfExists(tmpArchive);
                archiver.compress(filtered, tmpArchive);
                moveReplacing(tmpArchive, archive);
            }
            invalidateCache(month);
            return true;
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: purge cold month " + month + " failed", ex);
        } finally {
            try {
                Files.deleteIfExists(filtered);
                Files.deleteIfExists(tmpArchive);
            } catch (IOException ex) {
                log.warn("metadata archive: unable to clean purge temp files: {}", ex.toString());
            }
        }
    }

    private record FilterResult(boolean changed, int records) {
    }

    private FilterResult filterFile(Path source, Predicate<ArchivedSlotMetadata> remove, Path target) {
        // 写了一半的文件头（崩溃残留）没有可保留的记录，按空文件处理以允许删除/过滤。
        try {
            long size = Files.size(source);
            if (size < MetadataJournalFormat.LEGACY_HEADER_BYTES
                    || (size < MetadataJournalFormat.HEADER_BYTES
                            && !MetadataJournalFormat.isLegacyFormat(source))) {
                return new FilterResult(true, 0);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to stat " + source, ex);
        }
        long base = MetadataJournalFormat.readBaseEpochMillis(source);
        boolean[] changed = {false};
        int[] records = {0};
        try (MetadataJournalWriter writer = MetadataJournalWriter.create(target, base)) {
            MetadataJournalFormat.scan(source, true, sample -> {
                List<ArchivedSlotMetadata> kept = sample.slots().stream()
                        .filter(slot -> !remove.test(slot))
                        .toList();
                if (kept.size() != sample.slots().size()) {
                    changed[0] = true;
                }
                if (!kept.isEmpty()) {
                    try {
                        writer.append(sample.sampledAtMillis(), kept);
                        records[0]++;
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }
            });
            return new FilterResult(changed[0], records[0]);
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to filter " + source, ex);
        }
    }

    /// 按保留天数与总字节上限清理归档；返回删除的归档文件数。
    public int prune() {
        return withArchiveLock(() -> {
            closeCurrentWriter();
            Instant now = clock.instant();
            int deleted = 0;
            int retentionDays = properties.getRetentionDays();
            if (retentionDays > 0) {
                Instant cutoff = now.minus(retentionDays, ChronoUnit.DAYS);
                for (YearMonth month : availableMonths()) {
                    for (Path dayFile : listHotDayFiles(month)) {
                        LocalDate day = LocalDate.parse(dayFile.getFileName().toString().substring(0, 10));
                        Instant dayEnd = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                        if (!dayEnd.isAfter(cutoff)) {
                            try {
                                Files.deleteIfExists(dayFile);
                                deleted++;
                            } catch (IOException ex) {
                                log.warn("metadata archive: unable to prune {}: {}", dayFile, ex.toString());
                            }
                        }
                    }
                    Instant monthEnd = YearMonth.from(
                            month.atDay(1).plusMonths(1)).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                    if (!monthEnd.isAfter(cutoff) && Files.isRegularFile(coldArchivePath(month))) {
                        try {
                            Files.deleteIfExists(coldArchivePath(month));
                            invalidateCache(month);
                            deleted++;
                        } catch (IOException ex) {
                            log.warn("metadata archive: unable to prune {}: {}",
                                    coldArchivePath(month), ex.toString());
                        }
                    }
                }
            }
            deleted += enforceQuota();
            return deleted;
        });
    }

    private int enforceQuota() {
        long maxBytes = properties.getMaxBytes();
        if (maxBytes <= 0) {
            return 0;
        }
        long total = totalArchiveBytes();
        if (total <= maxBytes) {
            return 0;
        }
        int deleted = 0;
        List<YearMonth> coldMonths = new ArrayList<>();
        try (Stream<Path> listing = Files.isDirectory(coldRoot) ? Files.list(coldRoot) : Stream.empty()) {
            listing.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".7z"))
                    .map(name -> parseMonth(name.substring(0, name.length() - ".7z".length())))
                    .filter(Objects::nonNull)
                    .sorted()
                    .forEach(coldMonths::add);
        } catch (IOException ex) {
            log.warn("metadata archive: unable to list cold archives for quota: {}", ex.toString());
        }
        for (YearMonth month : coldMonths) {
            if (total <= maxBytes) {
                break;
            }
            Path archive = coldArchivePath(month);
            try {
                long size = Files.size(archive);
                Files.deleteIfExists(archive);
                total -= size;
                invalidateCache(month);
                deleted++;
            } catch (IOException ex) {
                log.warn("metadata archive: unable to delete cold archive {} for quota: {}",
                        archive, ex.toString());
            }
        }
        if (total > maxBytes) {
            log.warn("metadata archive: quota max-bytes={} still exceeded by hot/current data ({} bytes)",
                    maxBytes, total);
        }
        return deleted;
    }

    private long totalArchiveBytes() {
        long total = 0;
        for (YearMonth month : availableMonths()) {
            for (Path dayFile : listHotDayFiles(month)) {
                total += sizeOf(dayFile);
            }
            total += sizeOf(coldArchivePath(month));
        }
        return total;
    }

    private static long sizeOf(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.size(file) : 0L;
        } catch (IOException ex) {
            return 0L;
        }
    }

    /// 确保冷归档已解压到缓存并返回路径；缓存用归档大小+CRC32C 指纹判定，不依赖 mtime。
    private Path coldMergedFile(YearMonth month) {
        Path archive = coldArchivePath(month);
        if (!Files.isRegularFile(archive)) {
            throw new IllegalStateException("metadata archive: cold archive missing: " + archive);
        }
        synchronized (cacheLock) {
            Path cache = cacheFile(month);
            Path fingerprintFile = cacheFingerprintFile(month);
            try {
                String expected = fingerprint(archive);
                if (Files.isRegularFile(cache) && Files.isRegularFile(fingerprintFile)
                        && expected.equals(Files.readString(fingerprintFile).trim())) {
                    pruneCacheLocked(month);
                    return cache;
                }
                Files.createDirectories(cacheRoot);
                Path tmp = cacheRoot.resolve(month + ".bin.tmp");
                Files.deleteIfExists(tmp);
                try {
                    archiver.extractEntry(archive, month + ".bin", tmp);
                    moveReplacing(tmp, cache);
                    Files.writeString(fingerprintFile, expected);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                pruneCacheLocked(month);
                return cache;
            } catch (IOException ex) {
                throw new UncheckedIOException("metadata archive: unable to extract " + archive, ex);
            }
        }
    }

    private static String fingerprint(Path file) throws IOException {
        CRC32C crc = new CRC32C();
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                crc.update(buffer, 0, read);
            }
        }
        return Files.size(file) + ":" + Long.toHexString(crc.getValue());
    }

    private void invalidateCache(YearMonth month) {
        synchronized (cacheLock) {
            try {
                Files.deleteIfExists(cacheFile(month));
                Files.deleteIfExists(cacheFingerprintFile(month));
            } catch (IOException ex) {
                log.warn("metadata archive: unable to invalidate cache {}: {}", cacheFile(month), ex.toString());
            }
        }
    }

    private void pruneCache(YearMonth current) {
        synchronized (cacheLock) {
            pruneCacheLocked(current);
        }
    }

    private void pruneCacheLocked(YearMonth current) {
        if (!Files.isDirectory(cacheRoot)) {
            return;
        }
        try (Stream<Path> listing = Files.list(cacheRoot)) {
            List<Path> caches = listing
                    .filter(Files::isRegularFile)
                    .filter(path -> CACHE_FILE_NAME.matcher(path.getFileName().toString()).matches())
                    .sorted(Comparator.comparing((Path path) -> path.getFileName().toString()).reversed())
                    .toList();
            if (caches.size() <= coldCacheMonths) {
                return;
            }
            Set<String> keep = new HashSet<>();
            keep.add(cacheFile(current).getFileName().toString());
            for (Path path : caches) {
                if (keep.size() >= coldCacheMonths) {
                    break;
                }
                keep.add(path.getFileName().toString());
            }
            for (Path path : caches) {
                if (!keep.contains(path.getFileName().toString())) {
                    Files.deleteIfExists(path);
                    YearMonth month = parseMonth(path.getFileName().toString().substring(0, 7));
                    if (month != null) {
                        Files.deleteIfExists(cacheFingerprintFile(month));
                    }
                }
            }
        } catch (IOException ex) {
            log.warn("metadata archive: unable to prune cold cache: {}", ex.toString());
        }
    }

    private List<YearMonth> availableMonths() {
        Set<YearMonth> months = new TreeSet<>();
        months.addAll(listHotMonths());
        if (Files.isDirectory(coldRoot)) {
            try (Stream<Path> listing = Files.list(coldRoot)) {
                listing.filter(Files::isRegularFile)
                        .map(path -> path.getFileName().toString())
                        .filter(name -> name.endsWith(".7z"))
                        .map(name -> parseMonth(name.substring(0, name.length() - ".7z".length())))
                        .filter(Objects::nonNull)
                        .forEach(months::add);
            } catch (IOException ex) {
                throw new UncheckedIOException("metadata archive: unable to list cold archives", ex);
            }
        }
        return new ArrayList<>(months);
    }

    private List<YearMonth> listHotMonths() {
        if (!Files.isDirectory(hotRoot)) {
            return List.of();
        }
        try (Stream<Path> listing = Files.list(hotRoot)) {
            return listing
                    .filter(Files::isDirectory)
                    .map(path -> parseMonth(path.getFileName().toString()))
                    .filter(Objects::nonNull)
                    .filter(month -> !listHotDayFiles(month).isEmpty())
                    .sorted()
                    .toList();
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to list hot months", ex);
        }
    }

    private List<Path> listHotDayFiles(YearMonth month) {
        Path directory = hotMonthDirectory(month);
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> listing = Files.list(directory)) {
            return listing
                    .filter(Files::isRegularFile)
                    .filter(path -> DAY_FILE_NAME.matcher(path.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to list day files for " + month, ex);
        }
    }

    private static YearMonth parseMonth(String name) {
        Matcher matcher = MONTH_NAME.matcher(name);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return YearMonth.of(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static long monthStartMillis(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    }

    private static void moveReplacing(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isMissingFile(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof NoSuchFileException) {
                return true;
            }
        }
        return false;
    }

    private <T> T withArchiveLock(Supplier<T> action) {
        archiveLock.lock();
        try {
            Files.createDirectories(root);
            Path lockPath = root.resolve(LOCK_FILE);
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                return action.get();
            } catch (IOException ex) {
                throw new UncheckedIOException("metadata archive: unable to acquire archive lock " + lockPath, ex);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to create root " + root, ex);
        } finally {
            archiveLock.unlock();
        }
    }

    private void closeCurrentWriter() {
        if (currentWriter == null) {
            return;
        }
        try {
            currentWriter.close();
        } catch (IOException ex) {
            log.warn("metadata archive: unable to close day file {}: {}",
                    currentWriter.file(), ex.toString());
        } finally {
            currentWriter = null;
            currentWriterDay = null;
        }
    }

    public Path dayFile(LocalDate day) {
        return hotMonthDirectory(YearMonth.from(day)).resolve(day + ".bin");
    }

    public Path hotMonthDirectory(YearMonth month) {
        return hotRoot.resolve(month.toString());
    }

    public Path coldArchivePath(YearMonth month) {
        return coldRoot.resolve(month + ".7z");
    }

    public Path cacheFile(YearMonth month) {
        return cacheRoot.resolve(month + ".bin");
    }

    private Path cacheFingerprintFile(YearMonth month) {
        return cacheRoot.resolve(month + ".bin.fingerprint");
    }

    public Path root() {
        return root;
    }

    @PreDestroy
    public void close() {
        archiveLock.lock();
        try {
            closeCurrentWriter();
        } finally {
            archiveLock.unlock();
        }
    }
}
