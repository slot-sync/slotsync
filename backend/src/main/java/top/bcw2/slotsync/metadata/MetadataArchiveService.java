package top.bcw2.slotsync.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import top.bcw2.slotsync.config.MetadataArchiveProperties;

/// slot 元数据快照的采样、月度合并、7z 冷归档与历史取回。
///
/// ## 目录布局（根目录 `slotsync.metadata-archive.directory`，时间边界一律 UTC）
///
/// ```text
/// hot/YYYY-MM/YYYY-MM-DD.bin     热日志：当月每天的原始采样，基准时间是当天 00:00 UTC
/// cold/YYYY-MM.7z                冷归档：整月合并日志（唯一条目 YYYY-MM.bin，基准时间是当月 1 日 00:00 UTC）
/// work/                          合并与压缩过程中的临时文件（归档成功后清理）
/// cache/YYYY-MM.bin              从冷归档解压出的月日志缓存（按最近使用月份保留 cold-cache-months 份）
/// ```
///
/// ## 热判定 / 冷判定
///
/// [Tier#HOT]：该月目录下还有热日志（当月正在写的月份，或尚未完成归档的旧月份）；
/// [Tier#COLD]：没有热日志但存在 `cold/YYYY-MM.7z`；
/// [Tier#ABSENT]：两者都没有。取回时先按 [tierOf] 判定；如果某个月同时存在热日志和冷归档（例如刚归档完
/// 又有残留写入），会先在热日志里找，找不到再回退到冷归档。
///
/// ## 自动取回
///
/// [snapshotAt] 返回「不晚于给定时刻的最后一次采样」：
/// 1. 按月份从近到远枚举所有有热日志或有冷归档的月份；
/// 2. 热月直接顺序回放日文件；冷月先确保月日志已解压到缓存，再顺序回放；
/// 3. 从后往前找 `sampleTime <= at` 的第一条记录；找不到就继续上一个月份。
///
/// 冷归档中的月日志里，首字节 flag=1 的记录复用上一条的 slot 列表，所以回放时不需要原始日文件。
/// 二进制格式与逐字段读取步骤见 [MetadataJournalFormat]。
///
/// ## 生命周期
///
/// - 每 5 秒（可配）[sample] 一次：把当前活跃 slot 元数据写进当天热文件；
///   与上一条记录完全相同的 slot 列表只写 flag=1（1 字节）加采样时间 offset，不写 payload。
/// - 跨月后的第一次采样以及定时/启动扫描会调用 [finalizeCompletedMonths]，把已经结束的月份：
///   按时间顺序合并所有日文件（跨日重复快照会写成 flag=1；每个合并文件的第一条始终是完整记录）-> 7z 压缩 -> 原子改名到 `cold/` ->
///   删除热文件。归档失败时保留热文件，下一轮重试。
@Service
public class MetadataArchiveService {

    private static final Logger log = LoggerFactory.getLogger(MetadataArchiveService.class);

    private static final Pattern MONTH_NAME = Pattern.compile("^(\\d{4})-(\\d{2})$");
    private static final Pattern DAY_FILE_NAME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}\\.bin$");
    private static final Pattern CACHE_FILE_NAME = Pattern.compile("^\\d{4}-\\d{2}\\.bin$");

    /// 某个月份当前所处的存储层。
    public enum Tier {
        /// 还有热日志，可直接读取。
        HOT,
        /// 只有 7z 冷归档，需要解压后读取。
        COLD,
        /// 既没有热日志也没有冷归档。
        ABSENT
    }

    private final MetadataSnapshotSource source;
    private final Clock clock;
    private final SevenZipArchiver archiver;
    private final int coldCacheMonths;
    private final Path root;
    private final Path hotRoot;
    private final Path coldRoot;
    private final Path workRoot;
    private final Path cacheRoot;

    private MetadataJournalWriter currentWriter;
    private LocalDate currentWriterDay;
    private YearMonth lastSampledMonth;

    /// Spring 使用的构造器：真实数据源 + 系统 UTC 时钟。
    @Autowired
    public MetadataArchiveService(MetadataSnapshotSource source, MetadataArchiveProperties properties) {
        this(source, properties, Clock.systemUTC(), new SevenZipArchiver(properties));
    }

    /// 测试/嵌入使用的构造器：可注入时钟与归档器实现（归档器仍调用 7z 命令行）。
    public MetadataArchiveService(MetadataSnapshotSource source, MetadataArchiveProperties properties,
            Clock clock, SevenZipArchiver archiver) {
        this.source = Objects.requireNonNull(source, "source");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.archiver = Objects.requireNonNull(archiver, "archiver");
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

    /// 采样一次并追加到当天热日志。
    ///
    /// 跨月时先归档所有已结束月份（失败只记日志，不阻塞当月采样）。
    /// 数据源读取失败时抛出异常，由调度器记录并等下一轮；本次不写任何人造记录。
    public synchronized void sample() {
        Instant now = clock.instant();
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        YearMonth month = YearMonth.from(day);

        if (lastSampledMonth == null || !lastSampledMonth.equals(month)) {
            try {
                finalizeCompletedMonths(now);
            } catch (RuntimeException ex) {
                log.warn("metadata archive: finalize completed months failed: {}", ex.toString());
            }
        }

        List<ArchivedSlotMetadata> slots = new MetadataSnapshot(now, source.capture()).slots();
        ensureWriter(day);
        try {
            currentWriter.append(now.toEpochMilli(), slots);
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to append sample", ex);
        }
        lastSampledMonth = month;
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

    /// 归档所有早于当前 UTC 月份的未归档热月份，返回归档的月份数。
    public synchronized int finalizeCompletedMonths() {
        return finalizeCompletedMonths(clock.instant());
    }

    /// 归档所有早于 `now` 所在 UTC 月份的未归档热月份。
    public synchronized int finalizeCompletedMonths(Instant now) {
        YearMonth currentMonth = YearMonth.from(now.atOffset(ZoneOffset.UTC));
        int finalized = 0;
        for (YearMonth month : listHotMonths()) {
            if (month.isBefore(currentMonth)) {
                finalizeMonth(month);
                finalized++;
            }
        }
        return finalized;
    }

    /// 归档单个月份：合并当天所有日文件 -> 7z -> 原子替换冷归档 -> 删除热文件。
    ///
    /// 没有热日志时直接返回（幂等）。压缩或改名失败时热日志保持原样，下一轮可以重试。
    public synchronized void finalizeMonth(YearMonth month) {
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
            try (MetadataJournalWriter writer = MetadataJournalWriter.create(merged, monthStartMillis(month))) {
                for (Path dayFile : dayFiles) {
                    MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(dayFile);
                    for (MetadataJournalFormat.Sample sample : journal.samples()) {
                        // 合并时重新按上一条记录判定 flag：跨日重复也会变成 flag=1。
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

        // 归档已原子落位后才清理热数据；即使清理失败，冷归档也已经可读，
        // 下次 finalize 会从残留热文件重建同样的月日志并覆盖归档。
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
            // 还有删不掉或新写入的日文件，保留目录即可。
        } catch (IOException ex) {
            log.warn("metadata archive: unable to delete hot month directory: {}", ex.toString());
        }
        try {
            Files.deleteIfExists(cacheFile(month));
        } catch (IOException ex) {
            log.warn("metadata archive: unable to invalidate cache {}: {}", cacheFile(month), ex.toString());
        }
        pruneCache(month);
        log.info("metadata archive: finalized {} ({} day segment(s))", month, dayFiles.size());
    }

    /// 判定某个月份所在存储层。
    public Tier tierOf(YearMonth month) {
        if (!listHotDayFiles(month).isEmpty()) {
            return Tier.HOT;
        }
        if (Files.isRegularFile(coldArchivePath(month))) {
            return Tier.COLD;
        }
        return Tier.ABSENT;
    }

    /// 自动取回：返回不晚于 `at` 的最后一次采样快照。
    ///
    /// 会跨日、跨月向前查找；当前月在热日志里，历史月份透明地从 7z 冷归档解压读取。
    public synchronized Optional<MetadataSnapshot> snapshotAt(Instant at) {
        Objects.requireNonNull(at, "at");
        long atMillis = at.toEpochMilli();
        List<YearMonth> months = availableMonths();
        months.sort(Comparator.reverseOrder());

        for (YearMonth month : months) {
            if (monthStartMillis(month) > atMillis) {
                continue;
            }
            Tier tier = tierOf(month);
            if (tier == Tier.ABSENT) {
                continue;
            }
            if (tier == Tier.HOT) {
                Optional<MetadataSnapshot> found = findInHot(month, atMillis);
                if (found.isPresent()) {
                    return found;
                }
                // 同时存在热日志与冷归档时（例如归档后又有残留写入），热日志里没有早于 at 的记录，
                // 再回退到该月的冷归档。
                if (Files.isRegularFile(coldArchivePath(month))) {
                    found = findInCold(month, atMillis);
                    if (found.isPresent()) {
                        return found;
                    }
                }
            } else {
                Optional<MetadataSnapshot> found = findInCold(month, atMillis);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    /// 取回当前时刻之前（含当前）的最后一次快照。
    public Optional<MetadataSnapshot> latestSnapshot() {
        return snapshotAt(clock.instant());
    }

    private Optional<MetadataSnapshot> findInHot(YearMonth month, long atMillis) {
        List<Path> dayFiles = new ArrayList<>(listHotDayFiles(month));
        dayFiles.sort(Comparator.comparing(path -> path.getFileName().toString()));
        for (int i = dayFiles.size() - 1; i >= 0; i--) {
            MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(dayFiles.get(i));
            Optional<MetadataSnapshot> found = findLastAtOrBefore(journal.samples(), atMillis);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private Optional<MetadataSnapshot> findInCold(YearMonth month, long atMillis) {
        Path merged = coldMergedFile(month);
        MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(merged);
        return findLastAtOrBefore(journal.samples(), atMillis);
    }

    private static Optional<MetadataSnapshot> findLastAtOrBefore(
            List<MetadataJournalFormat.Sample> samples, long atMillis) {
        for (int i = samples.size() - 1; i >= 0; i--) {
            MetadataJournalFormat.Sample sample = samples.get(i);
            if (sample.sampledAtMillis() <= atMillis) {
                return Optional.of(new MetadataSnapshot(
                        Instant.ofEpochMilli(sample.sampledAtMillis()), sample.slots()));
            }
        }
        return Optional.empty();
    }

    /// 确保冷归档已解压到缓存文件并返回该文件路径。
    private Path coldMergedFile(YearMonth month) {
        Path archive = coldArchivePath(month);
        if (!Files.isRegularFile(archive)) {
            throw new IllegalStateException("metadata archive: cold archive missing: " + archive);
        }
        Path cache = cacheFile(month);
        try {
            if (Files.isRegularFile(cache)
                    && Files.getLastModifiedTime(cache).compareTo(Files.getLastModifiedTime(archive)) >= 0) {
                pruneCache(month);
                return cache;
            }
            Files.createDirectories(cacheRoot);
            Path tmp = cacheRoot.resolve(month + ".bin.tmp");
            Files.deleteIfExists(tmp);
            try {
                archiver.extractEntry(archive, month + ".bin", tmp);
                moveReplacing(tmp, cache);
            } finally {
                Files.deleteIfExists(tmp);
            }
            pruneCache(month);
            return cache;
        } catch (IOException ex) {
            throw new UncheckedIOException("metadata archive: unable to extract " + archive, ex);
        }
    }

    /// 缓存按月份保留：当前查询月份 + 最近的其它月份，总数不超过 coldCacheMonths。
    private void pruneCache(YearMonth current) {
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
                }
            }
        } catch (IOException ex) {
            log.warn("metadata archive: unable to prune cold cache: {}", ex.toString());
        }
    }

    private List<YearMonth> availableMonths() {
        Set<YearMonth> months = new TreeSet<>();
        months.addAll(listHotMonths());
        Path cold = coldRoot;
        if (Files.isDirectory(cold)) {
            try (Stream<Path> listing = Files.list(cold)) {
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

    /// 热数据路径：当天 00:00 UTC 为基准的日日志。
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

    public Path root() {
        return root;
    }

    /// 应用关闭时刷盘并关闭当前日文件。
    @PreDestroy
    public synchronized void close() {
        closeCurrentWriter();
    }
}
