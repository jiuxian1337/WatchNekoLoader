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

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;

/**
 * 从 GitHub Releases 拉取最新 WatchNeko，在服务端启动时把它加载起来。
 *
 * <p>启动流程：找插件目录里已有的产物 → 查最新版 → 本地内容哈希就是最新版时跳过下载 →
 * 否则下载到插件目录 → 加载并启用 → 删掉旧版本。产物不删，下次开服直接复用。
 *
 * <p>产物是插件目录下的 {@code *.watchneko}，不是 {@code .jar}：服务端开服时会自己扫描
 * {@code .jar} 并加载，而这份文件必须等查完版本后再决定加不加载。用别的后缀既让服务端
 * 跳过它，又让文件留在插件目录里、重启后还能复用。
 *
 * <p>网络查不到最新版、或新版下载失败但本地已有产物时，<b>照常用本地那份开服</b>，
 * 只打警告。完全没有可用产物才关服——没有反作弊就不开服。
 *
 * <p>本类只管编排，怎么查版本见 {@link ReleaseClient}，怎么下载校验见
 * {@link ArtifactDownloader}，怎么管理产物见 {@link ArtifactStore}。
 */
public final class WatchNekoLoaderPlugin extends JavaPlugin {

    /** 连不上 GitHub 且本地没有备用产物时的查询次数：这时重试是唯一出路。 */
    private static final int DISCOVERY_ATTEMPTS = 3;

    /** 下载的尝试次数，用完还失败就改用本地产物（没有就关服）。 */
    private static final int DOWNLOAD_ATTEMPTS = 3;

    /** 两次尝试之间的间隔。不给停顿的话三次会在同一瞬间全部失败，重试就没有意义了。 */
    private static final long RETRY_DELAY_MILLIS = 2000L;

    @Override
    public void onEnable() {
        ArtifactStore store = new ArtifactStore(
                resolvePluginsDirectory(), getDataFolder().toPath(), getLogger());

        if (refuseIfAlreadyLoadedByServer()) {
            return;
        }

        InstalledArtifact installed = store.findInstalled(getDataFolder().toPath());

        ReleaseInfo release = fetchLatest(new ReleaseClient(getLogger()), installed != null);
        if (release == null) {
            fallBackToLocal(store, installed, "查不到最新版本");
            return;
        }

        if (isUpToDate(installed, release)) {
            getLogger().info("本地已是最新最热WatchNeko版本：" + installed.version() + "，跳过下载");
            start(store, installed);
            return;
        }

        InstalledArtifact downloaded = downloadWithRetry(new ReleaseClient(getLogger()), store, release);
        if (downloaded != null) {
            start(store, downloaded);
            return;
        }

        fallBackToLocal(store, installed, "新版下载失败");
    }

    /**
     * 加载并启用产物的统一出口：加载失败一律关服，产物保留。
     *
     * <p>旧版本在加载前就清掉：Windows 上被加载的 jar 会一直锁定到进程退出，
     * 加载完再删就删不掉了，旧版本会一直堆在插件目录里。
     *
     * @param ready 已经确认过身份的产物
     */
    private void start(ArtifactStore store, InstalledArtifact ready) {
        store.keepOnly(ready);

        if (loadAndEnable(store, ready)) {
            return;
        }

        getLogger().severe("WatchNeko 没能加载起来，没有反作弊就不开服了");
        getLogger().severe("产物保留在 " + ready.path() + "，可据此排查问题");
        getServer().shutdown();
    }

    /** 无法获取最新版时的收尾：有本地产物就照常用，没有就关服。 */
    private void fallBackToLocal(ArtifactStore store, InstalledArtifact installed, String reason) {
        if (installed == null) {
            getLogger().severe(reason + "，本地也没有可用的 WatchNeko，没有反作弊就不开服了");
            getServer().shutdown();
            return;
        }
        getLogger().warning(reason + "，沿用本地已有的 WatchNeko " + installed.version() + " 开服");
        start(store, installed);
    }

    /**
     * 服务端已经自己加载了 WatchNeko 时，放弃接管。
     *
     * <p>这只会发生在用户手动往插件目录放了一份 WatchNeko 的 jar：那种文件在本插件
     * 运行之前就被服务端扫描并加载了。此时再加载一份会撞插件名，只能提示用户自己删掉它。
     *
     * @return 是否因此跳过了后续全部逻辑
     */
    private boolean refuseIfAlreadyLoadedByServer() {
        Plugin loaded = getServer().getPluginManager().getPlugin("WatchNeko");
        if (loaded == null) {
            return false;
        }
        getLogger().warning("WatchNeko 已经被服务端自己加载了（" + loaded.getDescription().getFullName() + "）");
        getLogger().warning("本插件不会重复加载，也不会自动更新它");
        getLogger().warning("想让本插件接管自动更新，请删掉插件目录里的 WatchNeko jar 后重启服务器");
        return true;
    }

    /**
     * 查最新版。
     *
     * <p>本地已有可用产物时只查一次：查不到就直接用它开服，重试只会拖慢启动。
     * 本地什么都没有时重试几次——这时查不到就只能关服，值得多等一会儿。
     */
    private ReleaseInfo fetchLatest(ReleaseClient client, boolean hasLocalFallback) {
        int attempts = hasLocalFallback ? 1 : DISCOVERY_ATTEMPTS;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return client.fetchLatest();
            } catch (Exception e) {
                getLogger().warning("第 " + attempt + "/" + attempts + " 次查询版本失败：" + e);
                if (attempt == attempts || !delay()) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * 下载产物，全部失败返回 {@code null}。
     *
     * @return 下好并确认过身份的产物
     */
    private InstalledArtifact downloadWithRetry(ReleaseClient client, ArtifactStore store,
                                                ReleaseInfo release) {
        Path target = store.targetFor(release.assetName());
        for (int attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
            try {
                new ArtifactDownloader(getLogger()).download(release, target);

                InstalledArtifact downloaded = store.identify(target);
                if (downloaded == null) {
                    // 服务端能接受的文件这里却认不出：删掉，别留个坏文件下次又被扫到
                    Files.deleteIfExists(target);
                    throw new IllegalStateException("下载到的文件不是可用的 WatchNeko 产物");
                }
                return downloaded;
            } catch (Exception e) {
                getLogger().warning("第 " + attempt + "/" + DOWNLOAD_ATTEMPTS + " 次下载失败：" + e);
                if (attempt == DOWNLOAD_ATTEMPTS || !delay()) {
                    return null;
                }
                // 重试前重新查版本：这期间可能刚好发了新版，别抱着旧信息重试
                try {
                    release = client.fetchLatest();
                    target = store.targetFor(release.assetName());
                } catch (Exception ignored) {
                    // 查不到就继续用手里这份信息重试
                }
            }
        }
        return null;
    }

    /**
     * 本地那份是否就是最新版。
     *
     * <p>判断依据是<b>内容哈希</b>，不是文件名、也不是「版本号看起来一样」。
     * 上游有过 tag 与产物文件名对不上的历史，按名字判断会漏更新。
     * 走网页端兜底路径时拿不到哈希，才退化为比较版本号。
     */
    private static boolean isUpToDate(InstalledArtifact installed, ReleaseInfo release) {
        if (installed == null) {
            return false;
        }
        if (release.sha256() != null) {
            return release.sha256().equalsIgnoreCase(installed.sha256());
        }
        return release.version().equals(installed.version());
    }

    /**
     * 加载并启用。
     *
     * <p>常驻产物用的是 {@code .watchneko} 后缀，而服务端的插件加载器只认 {@code .jar}，
     * 所以先给它准备一个临时副本再交给服务端。
     *
     * <p>{@code loadPlugin} 只登记插件，不会触发 {@code onLoad}——那是服务端加载普通插件时
     * 自己做的，这里绕过那条路径，所以要手动补上，否则 WatchNeko 会跳过它的初始化。
     *
     * <p>目标插件在 onLoad / onEnable 里抛的任何东西都不该把加载器一起带走，但也绝不能吞掉：
     * 加载失败意味着服务端即将在无防护状态下运行，这个结果由调用方处理。
     *
     * @return 是否成功加载并启用
     */
    private boolean loadAndEnable(ArtifactStore store, InstalledArtifact artifact) {
        Path staging = null;
        try {
            staging = store.prepareForLoading(artifact);
            getLogger().info("正在加载最新最热WatchNeko");
            Plugin plugin = getServer().getPluginManager().loadPlugin(staging.toFile());
            if (plugin == null) {
                throw new IllegalStateException("服务端没能识别这个产物");
            }
            plugin.onLoad();
            getServer().getPluginManager().enablePlugin(plugin);
            return true;
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "WatchNeko 加载失败", e);
            return false;
        } finally {
            if (staging != null) {
                store.discardStaging(staging);
            }
        }
    }

    /**
     * 服务端插件目录。优先用本插件自己所在的位置，它一定就是服务端扫描的那个目录；
     * 拿不到时退回数据目录的上级。
     */
    private Path resolvePluginsDirectory() {
        try {
            Path ownFile = getFile().toPath().toAbsolutePath();
            Path parent = ownFile.getParent();
            if (parent != null && Files.isDirectory(parent)) {
                return parent;
            }
        } catch (Exception ignored) {
            // 下面退回数据目录的上级
        }
        return getDataFolder().toPath().toAbsolutePath().getParent();
    }

    /** @return 是否顺利等完；被中断时返回 false */
    private boolean delay() {
        try {
            Thread.sleep(RETRY_DELAY_MILLIS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
