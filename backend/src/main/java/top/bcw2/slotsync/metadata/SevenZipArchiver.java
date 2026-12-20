package top.bcw2.slotsync.metadata;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import top.bcw2.slotsync.config.MetadataArchiveProperties;

/// 外部 7z 命令行封装：月度合并文件 -> `.7z`，冷取回时再把单个条目解压出来。
///
/// 选择调用 7-Zip 可执行文件而不是引入 Java 压缩库，是因为仓库已经按「使用 7z 压缩」约定，
/// 并且项目构建里没有可用的 LZMA/XZ 依赖。可执行文件路径由
/// `slotsync.metadata-archive.seven-zip-command` 指定；留空时自动探测 PATH 与常见安装路径。
///
/// 归档内只有一个条目：`<YYYY-MM>.bin`（合并后的月日志），不保留日文件目录结构。
public class SevenZipArchiver {

    private static final Duration PROCESS_TIMEOUT = Duration.ofMinutes(30);

    private final String configuredCommand;
    private final int level;
    private volatile Path executable;

    public SevenZipArchiver(MetadataArchiveProperties properties) {
        this.configuredCommand = properties.getSevenZipCommand() == null
                ? ""
                : properties.getSevenZipCommand().trim();
        int configuredLevel = properties.getSevenZipLevel();
        this.level = Math.max(0, Math.min(9, configuredLevel));
    }

    /// 7z 是否可用（供测试/启动自检判断）。
    public boolean isAvailable() {
        try {
            executable();
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /// 把 `sourceFile` 压缩成 `archiveFile`；条目名就是 `sourceFile` 的文件名。
    ///
    /// 调用方负责使用临时归档名并原子改名，失败时清理；这里不检查目标文件是否已存在。
    public void compress(Path sourceFile, Path archiveFile) {
        Path source = sourceFile.toAbsolutePath();
        Path archive = archiveFile.toAbsolutePath();
        if (!Files.isRegularFile(source)) {
            throw new IllegalStateException("metadata archive: source file missing: " + source);
        }
        ProcessResult result = run(List.of(
                "a", "-t7z", "-mx=" + level, "-y",
                archive.toString(),
                source.getFileName().toString()),
                source.getParent(),
                null);
        if (result.exitCode() != 0) {
            throw new IllegalStateException(
                    "metadata archive: 7z compress failed (exit " + result.exitCode() + ") for " + source
                            + ": " + result.stderr());
        }
        try {
            if (!Files.isRegularFile(archive) || Files.size(archive) == 0) {
                throw new IllegalStateException("metadata archive: 7z produced no archive: " + archive);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("metadata archive: unable to inspect archive " + archive, ex);
        }
    }

    /// 从归档中把单个条目解压到 `targetFile`（通过 `7z e -so` 重定向标准输出，不落地其他文件）。
    public void extractEntry(Path archiveFile, String entryName, Path targetFile) {
        Path archive = archiveFile.toAbsolutePath();
        Path target = targetFile.toAbsolutePath();
        if (!Files.isRegularFile(archive)) {
            throw new IllegalStateException("metadata archive: archive missing: " + archive);
        }
        try {
            Files.createDirectories(target.getParent());
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            throw new IllegalStateException("metadata archive: unable to prepare extraction target " + target, ex);
        }
        ProcessResult result = run(List.of(
                "e", "-so", "-y",
                archive.toString(),
                entryName),
                null,
                target);
        boolean hasOutput = false;
        try {
            hasOutput = Files.isRegularFile(target) && Files.size(target) > 0;
        } catch (IOException ignored) {
            // 下面按解压失败处理。
        }
        if (result.exitCode() != 0 || !hasOutput) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
                // 清理失败不覆盖原始错误。
            }
            throw new IllegalStateException(
                    "metadata archive: 7z extract failed (exit " + result.exitCode() + ") entry=" + entryName
                            + " in " + archive + ": " + result.stderr());
        }
    }

    /// 启动自检：配置/探测不到 7z 时直接失败，避免运行时才发现归档失败。
    public void verifyAvailable() {
        if (!isAvailable()) {
            throw new IllegalStateException(
                    "metadata archive: 7z executable not found or unusable; install 7-Zip or set "
                            + "slotsync.metadata-archive.seven-zip-command");
        }
    }

    private record ProcessResult(int exitCode, String stderr) {
    }

    private ProcessResult run(List<String> args, Path workingDirectory, Path stdoutFile) {
        List<String> command = new ArrayList<>();
        command.add(executable().toString());
        command.addAll(args);

        ProcessBuilder builder = new ProcessBuilder(command);
        if (workingDirectory != null) {
            builder.directory(workingDirectory.toFile());
        }
        if (stdoutFile != null) {
            builder.redirectOutput(stdoutFile.toFile());
        } else {
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        }
        builder.redirectError(ProcessBuilder.Redirect.PIPE);

        Process process;
        try {
            process = builder.start();
        } catch (IOException ex) {
            throw new IllegalStateException("metadata archive: unable to start 7z: " + executable(), ex);
        }
        AtomicReference<String> stderr = new AtomicReference<>("");
        Thread stderrReader = Thread.ofVirtual().start(() -> {
            try {
                stderr.set(readLimited(process.getErrorStream(), 8192));
            } catch (IOException ex) {
                stderr.set("unable to read stderr: " + ex);
            }
        });
        try {
            boolean finished = process.waitFor(PROCESS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            stderrReader.join(5000);
            if (!finished) {
                throw new IllegalStateException("metadata archive: 7z timed out: " + command
                        + " stderr=" + stderr.get());
            }
            return new ProcessResult(process.exitValue(), stderr.get());
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            stderrReader.interrupt();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("metadata archive: interrupted while waiting for 7z", ex);
        }
    }

    private static String readLimited(java.io.InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            int remaining = maxBytes - out.size();
            if (remaining > 0) {
                out.write(buffer, 0, Math.min(read, remaining));
            }
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /// 解析 7z 可执行文件：显式配置优先，否则 PATH，再否则常见安装路径。
    Path executable() {
        Path resolved = executable;
        if (resolved == null) {
            synchronized (this) {
                if (executable == null) {
                    executable = resolveExecutable();
                }
                resolved = executable;
            }
        }
        return resolved;
    }

    private Path resolveExecutable() {
        if (!configuredCommand.isEmpty()) {
            Path configured = Path.of(configuredCommand);
            if (Files.isRegularFile(configured)) {
                return configured.toAbsolutePath().normalize();
            }
            Path onPath = findOnPath(configuredCommand);
            if (onPath != null) {
                return onPath;
            }
            throw new IllegalStateException(
                    "metadata archive: configured 7z executable not found: " + configuredCommand
                            + " (set slotsync.metadata-archive.seven-zip-command)");
        }

        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> names = windows ? List.of("7z.exe", "7za.exe") : List.of("7z", "7za");
        for (String name : names) {
            Path onPath = findOnPath(name);
            if (onPath != null) {
                return onPath;
            }
        }
        List<Path> known = windows
                ? List.of(
                        Path.of("C:\\Program Files\\7-Zip\\7z.exe"),
                        Path.of("C:\\Program Files (x86)\\7-Zip\\7z.exe"))
                : List.of(
                        Path.of("/usr/bin/7z"),
                        Path.of("/usr/local/bin/7z"),
                        Path.of("/opt/homebrew/bin/7z"));
        for (Path candidate : known) {
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException(
                "metadata archive: 7z executable not found; install 7-Zip or set "
                        + "slotsync.metadata-archive.seven-zip-command");
    }

    private static Path findOnPath(String executableName) {
        Path direct = Path.of(executableName);
        if (direct.getNameCount() > 1 || direct.isAbsolute()) {
            return Files.isRegularFile(direct) ? direct.toAbsolutePath().normalize() : null;
        }
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return null;
        }
        for (String directory : path.split(File.pathSeparator)) {
            if (directory.isBlank()) {
                continue;
            }
            Path candidate = Path.of(directory).resolve(executableName);
            if (Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }
}
