/*
 * WatchNekoLoader — 服务端启动时自动拉取并加载最新版 WatchNeko 反作弊
 * Copyright (C) 2026 jiuxian1337 (P01_4rU5er)
 *
 * 本程序是自由软件：你可以遵照自由软件基金会发布的 GNU 通用公共许可证
 * （第 3 版）条款重新发布和/或修改它。
 *
 * 本程序的发布是希望它能有用，但不提供任何担保，甚至不提供可商售性或
 * 适用于特定用途的默示担保。详见 GNU 通用公共许可证。
 *
 * 你已经随本程序收到一份 GNU 通用公共许可证的副本。如果没有，
 * 见 <https://www.gnu.org/licenses/>。
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package cc.watchneko.loader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * 把 release 里的产物下到 {@code plugins/} 下的常驻文件。
 *
 * <p>选源是让所有来源<b>同时真下</b>：谁先下满 {@value #LEAD_BYTES} 字节谁接着下完，
 * 其余来源立刻取消。用实测速度而不是 ping、也不是首包延迟——线路的真实能力只有真的
 * 传起数据来才看得见，建连快不代表持续带宽高（实测过首包 109ms 只有 2MB/s、
 * 首包 13 秒却有 18MB/s 的情况）。
 *
 * <p>赢家已经读到的那 {@value #LEAD_BYTES} 字节就是产物开头，直接写进文件接着下，
 * 不会因为选源而多下一次。落败的来源只白下了不到 1MB，代价远小于选错线路。
 *
 * <p>写盘时每前进 10% 打一条进度。SHA-256 边读边算——不能为了校验把文件再读第二遍。
 * 校验不过就把半成品删掉并抛异常，由上层决定要不要重试。
 */
public final class ArtifactDownloader {

    /**
     * 领先门槛：谁先拿到这么多字节谁胜出。
     *
     * <p>太小会把「建连快但带宽差」的来源选上来（开头那点数据可能来自突发或缓存），
     * 太大则让每次开服多等。1MB 在 10MB 级别的产物上足够区分两者，正常网络下
     * 拿到它只要一两百毫秒。
     */
    private static final int LEAD_BYTES = 1 << 20;

    /** 等某个来源下满领先门槛的总上限。全部来源都没做到就说明网真的不通。 */
    private static final Duration RACE_TIMEOUT = Duration.ofSeconds(20);

    /** 单次连接的上限。堵住的连接必须尽快放弃，否则并发就失去意义。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);

    /** 单个来源从发起到收到响应头的上限。 */
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(30);

    /** 选源阶段某个来源多久没新数据就判定为卡住并放弃。 */
    private static final Duration RACE_STALL_TIMEOUT = Duration.ofSeconds(8);

    private static final int BAR_WIDTH = 20;

    private static final String USER_AGENT = "jiuxian-baka-WatchNekoLoader/1.0";

    private final Logger logger;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            // 静态站/CDN 常用 302 把请求转到别处
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public ArtifactDownloader(Logger logger) {
        this.logger = logger;
    }

    /**
     * 把 {@code release} 的产物下载到 {@code target}。
     *
     * @return 落盘后的文件路径
     * @throws Exception 所有来源都失败，或 SHA-256 校验不通过
     */
    public Path download(ReleaseInfo release, Path target) throws Exception {
        Files.createDirectories(target.getParent());
        // 半成品先写到 .part：它不是产物文件，下完了才改名，中断时也不会被当成可用产物
        Path partial = target.resolveSibling(target.getFileName() + ".part");

        logger.info("准备开始下载最新最热WatchNeko");
        Probe winner = null;
        try {
            winner = race(release.sources());
            logger.info("选定的下载源：" + winner.source.label()
                    + "（先下满 1MB，用时 " + winner.elapsedMillis() + "ms）");

            try (InputStream body = winner.stream) {
                return write(body, winner, partial, release, target);
            }
        } catch (Exception e) {
            Files.deleteIfExists(partial);
            throw e;
        } finally {
            // race() 之后任何一步失败，这条已经建立的连接都归这里关，否则它会挂到进程退出。
            // 正常路径上流已经被 try-with-resources 关掉，重复关闭是安全的
            if (winner != null) {
                closeQuietly(winner.stream);
            }
        }
    }

    /**
     * 所有来源同时开下，第一个下满 {@link #LEAD_BYTES} 的胜出，其余立刻取消。
     *
     * <p>取消落败来源靠关流：它们的读取线程阻塞在 {@code read} 上，关掉流会立刻抛出异常退出。
     */
    private Probe race(List<DownloadSource> sources) throws Exception {
        if (sources.isEmpty()) {
            throw new IllegalStateException("没有任何可用的下载来源");
        }

        List<Probe> probes = new ArrayList<>(sources.size());
        AtomicReference<Probe> winner = new AtomicReference<>();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (DownloadSource source : sources) {
                Probe probe = new Probe(source, winner);
                probes.add(probe);
                executor.submit(() -> readLead(probe));
            }

            Probe decided = awaitWinner(probes, winner);
            for (Probe probe : probes) {
                if (probe != decided) {
                    probe.cancel();
                }
            }
            // 赢家宣布胜出后自己就停了，这里等它退出循环，确保之后只有主线程读这条流
            decided.awaitReaderExit();
            return decided;
        } catch (Exception e) {
            for (Probe probe : probes) {
                probe.cancel();
            }
            throw e;
        } finally {
            // 走到这里赢家已经交接完毕，落败来源的流也已经关掉，剩下的线程直接打断即可
            executor.shutdownNow();
        }
    }

    /**
     * 各来源在自己的虚拟线程里往下读，读到领先门槛就宣布胜出并停下。
     *
     * <p>整份产物比门槛还小时（不太可能，但别假设），读到的就是完整文件，同样算胜出。
     */
    private void readLead(Probe probe) {
        try {
            HttpResponse<InputStream> response = http.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(probe.source.url()))
                            .timeout(RESPONSE_TIMEOUT)
                            .header("User-Agent", USER_AGENT)
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                closeQuietly(response.body());
                probe.failure = new IllegalStateException("HTTP " + response.statusCode());
                return;
            }

            InputStream stream = response.body();
            probe.stream = stream;
            probe.contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            probe.startedNanos = System.nanoTime();

            boolean ended = false;
            while (probe.length < LEAD_BYTES) {
                int read = stream.read(probe.buffer, probe.length, LEAD_BYTES - probe.length);
                if (read < 0) {
                    ended = true;
                    break;
                }
                probe.length += read;
                probe.lastActivityNanos = System.nanoTime();
            }

            // 先到门槛的直接宣布胜出；晚一步的不必再争，交给 awaitWinner 取消。
            // 整份产物比门槛还小、或者流提前正常结束时，也已经读到了全部数据
            if (probe.length > 0 && (probe.length >= LEAD_BYTES || ended)) {
                if (probe.winner.compareAndSet(null, probe)) {
                    probe.wonNanos = System.nanoTime();
                }
            }
        } catch (Exception e) {
            probe.failure = e;
            // 被我们主动放弃的来源不必再报一次失败
            if (!probe.abandoned) {
                logger.warning(probe.source.label() + "不可用：" + describe(e));
            }
        } finally {
            probe.done = true;
        }
    }

    /**
     * 等第一个来源下满门槛。
     *
     * <p>顺手做两件事：把长期收不到数据的来源掐掉（否则它的读取线程会一直挂着，
     * 而 {@code HttpRequest.timeout} 只管到响应头，管不到 body）；全部来源都失败了
     * 就立刻报错，不必干等到超时。
     */
    private Probe awaitWinner(List<Probe> probes, AtomicReference<Probe> winner) throws Exception {
        long deadline = System.nanoTime() + RACE_TIMEOUT.toNanos();
        long stallNanos = RACE_STALL_TIMEOUT.toNanos();

        while (true) {
            Probe decided = winner.get();
            if (decided != null) {
                if (decided.failure != null) {
                    throw new IOException("来源在选源阶段失败：" + describe(decided.failure),
                            decided.failure);
                }
                if (decided.length == 0) {
                    throw new IOException("来源没有返回任何数据");
                }
                return decided;
            }

            long now = System.nanoTime();
            if (now >= deadline) {
                throw new IllegalStateException(
                        "所有来源都没能在 " + RACE_TIMEOUT.toSeconds() + " 秒内下满 1MB");
            }

            boolean allFailed = true;
            boolean anyStalled = false;
            Exception lastFailure = null;
            for (Probe probe : probes) {
                if (winner.get() != null) {
                    break;
                }
                if (!probe.done) {
                    allFailed = false;
                    long started = probe.startedNanos;
                    long lastActivity = probe.lastActivityNanos;
                    // 还没拿到响应头的来源由连接/响应超时管，这里只管已经开始收数据却不动的
                    if (started != 0L && lastActivity != 0L && now - lastActivity > stallNanos) {
                        anyStalled = true;
                        probe.cancel();
                    }
                } else if (probe.failure != null) {
                    lastFailure = probe.failure;
                }
            }
            if (allFailed && winner.get() == null) {
                throw new IOException("所有来源都失败了"
                        + (anyStalled ? "（其中有的下到一半卡住）" : "")
                        + (lastFailure == null ? "" : "：" + describe(lastFailure)), lastFailure);
            }

            Thread.sleep(10L);
        }
    }

    /** 把选源时读到的开头写进文件，再顺着同一条连接读完剩下的。 */
    private Path write(InputStream body, Probe winner, Path partial, ReleaseInfo release, Path target)
            throws Exception {
        long total = winner.contentLength;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long received = winner.length;

        StallWatchdog watchdog = StallWatchdog.start(body);
        try (OutputStream out = Files.newOutputStream(partial)) {
            out.write(winner.buffer, 0, winner.length);
            digest.update(winner.buffer, 0, winner.length);
            int lastPercent = reportProgress(received, total, -1);

            byte[] buffer = new byte[8192];
            int read;
            while ((read = body.read(buffer)) != -1) {
                watchdog.progress();
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                received += read;
                lastPercent = reportProgress(received, total, lastPercent);
            }
            if (total > 0 && received == total && lastPercent < 100) {
                printProgress(received, total);
            }
        } finally {
            watchdog.stop();
        }

        // 没有哈希可比时（Atom 兜底路径），长度就是唯一的完整性依据：
        // 连接在最后一个完整缓冲区处断开时 read 会正常返回 -1，不比对就会把残缺的 jar 当成功
        if (total > 0 && received != total) {
            throw new IllegalStateException(
                    "下载不完整（应为 " + total + " 字节，实际 " + received + " 字节）");
        }

        verify(digest.digest(), release, partial);
        Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
        logger.info("下载完成，共 " + received + " 字节（来源：" + winner.source.label()
                + "），已保存到 " + target.getFileName());
        return target;
    }

    /**
     * 比对 release 登记的 SHA-256。
     *
     * <p>走 Atom 兜底路径时拿不到哈希，那种情况只打一条警告，不能让整次下载作废。
     */
    private void verify(byte[] hash, ReleaseInfo release, Path partial) throws IOException {
        if (release.sha256() == null) {
            logger.warning("没拿到这个版本的 SHA-256，跳过哈希校验");
            return;
        }

        String actual = HexFormat.of().formatHex(hash);
        if (!actual.equalsIgnoreCase(release.sha256())) {
            Files.deleteIfExists(partial);
            throw new IllegalStateException(
                    "SHA-256 校验失败（release 登记 " + release.sha256() + "，实际 " + actual + "）");
        }
        logger.info("SHA-256 校验通过：" + actual);
    }

    private int reportProgress(long received, long total, int lastPercent) {
        if (total <= 0) {
            return lastPercent;
        }
        int percent = (int) (received * 100 / total);
        if (percent / 10 > lastPercent / 10) {
            printProgress(received, total);
            return percent;
        }
        return lastPercent;
    }

    /** 把进度打成一条日志，例如 {@code 下载中 [########------------] 40% (3.8/9.4MB)}。 */
    private void printProgress(long received, long total) {
        int percent = (int) (received * 100 / total);
        int filled = percent * BAR_WIDTH / 100;

        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < BAR_WIDTH; i++) {
            bar.append(i < filled ? '#' : '-');
        }
        bar.append(']');

        logger.info("下载中 " + bar + " " + percent + "% ("
                + toMb(received) + "/" + toMb(total) + "MB)");
    }

    private static String toMb(long bytes) {
        return String.format("%.1f", bytes / 1024.0 / 1024.0);
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message != null ? message : error.getClass().getSimpleName();
    }

    private static void closeQuietly(InputStream stream) {
        try (InputStream ignored = stream) {
            // 只为关闭连接
        } catch (Exception ignored) {
            // 关不掉也不影响结果
        }
    }

    /** 一个来源的下载进度。读取线程写，仲裁线程读。 */
    private static final class Probe {

        private final DownloadSource source;
        private final byte[] buffer = new byte[LEAD_BYTES];
        private final AtomicReference<Probe> winner;

        private volatile InputStream stream;
        private volatile int length;
        private volatile long contentLength = -1L;
        private volatile boolean abandoned;
        private volatile boolean done;
        private volatile Exception failure;

        private volatile long startedNanos;
        private volatile long lastActivityNanos;
        private volatile long wonNanos;

        private Probe(DownloadSource source, AtomicReference<Probe> winner) {
            this.source = source;
            this.winner = winner;
        }

        /** 从开始收数据到宣布胜出用了多久。 */
        private long elapsedMillis() {
            long start = startedNanos;
            long won = wonNanos;
            if (start == 0L || won == 0L) {
                return 0L;
            }
            return (won - start) / 1_000_000L;
        }

        /**
         * 等读取线程退出。
         *
         * <p>赢家宣布胜出后就跳出循环了，通常几微秒内结束；这里是兜底，
         * 确保主线程接管这条流时不会有两个线程同时读。
         */
        private void awaitReaderExit() throws InterruptedException {
            for (int i = 0; i < 2000 && !done; i++) {
                Thread.sleep(1L);
            }
            if (!done) {
                throw new IllegalStateException("来源的读取线程没有按时退出");
            }
        }

        /** 放弃这个来源：关流会让阻塞中的 read 立刻抛异常退出。 */
        private void cancel() {
            abandoned = true;
            InputStream current = stream;
            if (current != null) {
                closeQuietly(current);
            }
        }
    }

    /** 在后台盯着传输是否卡死，卡住就关掉流。 */
    private static final class StallWatchdog {

        private static final Duration STALL_TIMEOUT = Duration.ofSeconds(30);
        private static final Duration CHECK_INTERVAL = Duration.ofSeconds(5);

        private final InputStream stream;
        private final AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final ScheduledExecutorService scheduler;

        private StallWatchdog(InputStream stream) {
            this.stream = stream;
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "WatchNekoLoader-stall-watchdog");
                thread.setDaemon(true);
                return thread;
            });
        }

        static StallWatchdog start(InputStream stream) {
            StallWatchdog watchdog = new StallWatchdog(stream);
            long timeoutNanos = STALL_TIMEOUT.toNanos();
            watchdog.scheduler.scheduleWithFixedDelay(() -> {
                if (System.nanoTime() - watchdog.lastActivity.get() <= timeoutNanos) {
                    return;
                }
                // 关流会让阻塞中的 read 抛 IOException，异常里有这条信息可供排查
                watchdog.stop();
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // 已经断了
                }
            }, CHECK_INTERVAL.toMillis(), CHECK_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
            return watchdog;
        }

        void progress() {
            lastActivity.set(System.nanoTime());
        }

        void stop() {
            if (stopped.compareAndSet(false, true)) {
                scheduler.shutdownNow();
            }
        }
    }
}
