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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.logging.Level;

/**
 * 从 GitHub Releases 拉取最新 WatchNeko，在服务端启动时把它加载起来。
 *
 * <p>启动流程：找回上次下好的产物 → 查最新版 → 本地内容哈希就是最新版时跳过下载 →
 * 否则下载到本插件数据目录 → 加载并启用 → 删掉旧版本。产物不删，下次开服直接复用。
 *
 * <p>产物存在本插件数据目录（{@code plugins/WatchNekoLoader/}）。<b>加载时把它以
 * {@value #LOADING_SUFFIX} 后缀放到 {@code plugins/} 根层</b>：Bukkit 按「加载文件所在目录 +
 * 插件名」算插件数据目录，放根层才能让 WatchNeko 的配置落到 {@code plugins/WatchNeko}。
 * 不能直接放 {@code .jar} 在根层——服务端开服时会先扫描那里的 {@code .jar} 自己加载掉，
 * 本插件就没机会查版本了。
 *
 * <p>为什么不能加载完再改数据目录：WatchNeko 的主类在<b>构造函数</b>里就把
 * {@code getDataFolder()} 的返回值存进了自己的 {@code GrimPlugin} 包装对象，
 * 构造函数在 {@code loadPlugin()} 内部就跑完了——等加载结束再反射改 Bukkit 的字段，
 * 它内部早就是旧路径了（实测确认）。
 *
 * <p>网络查不到最新版、或新版下载失败但本地已有产物时，<b>照常用本地那份开服</b>，
 * 只打警告。完全没有可用产物才关服——没有反作弊就不开服。
 *
 * <p>本类只管编排，怎么查版本见 {@link ReleaseClient}，怎么下载校验见
 * {@link ArtifactDownloader}，怎么管理产物见 {@link ArtifactStore}。
 */
public final class WatchNekoLoaderPlugin extends JavaPlugin {

    /**
     * 加载用副本的后缀。
     *
     * <p>必须不是 {@code .jar}：服务端开服时会扫描 {@code plugins/} 根层的 {@code .jar} 并
     * 自动加载。而它又必须在根层，数据目录才算得对。两者只能靠后缀区分。
     */
    private static final String LOADING_SUFFIX = ".loading";

    /** 连不上 GitHub 且本地没有备用产物时的查询次数：这时重试是唯一出路。 */
    private static final int DISCOVERY_ATTEMPTS = 3;

    /** 下载的尝试次数，用完还失败就改用本地产物（没有就关服）。 */
    private static final int DOWNLOAD_ATTEMPTS = 3;

    /** 两次尝试之间的间隔。不给停顿的话三次会在同一瞬间全部失败，重试就没有意义了。 */
    private static final long RETRY_DELAY_MILLIS = 2000L;

    private static final String WATCHNEKO = "WatchNeko";

    @Override
    public void onEnable() {
        Path pluginsDirectory = resolvePluginsDirectory();
        ArtifactStore store = new ArtifactStore(getDataFolder().toPath(), getLogger());
        WatchNekoPluginLoader loader = new WatchNekoPluginLoader(getServer(), getLogger());

        cleanupLeftovers(pluginsDirectory);
        migrateLegacyConfig(pluginsDirectory);

        if (refuseIfAlreadyLoadedByServer()) {
            return;
        }

        InstalledArtifact installed = store.findInstalled(pluginsDirectory);

        ReleaseInfo release = fetchLatest(new ReleaseClient(getLogger()), installed != null);
        if (release == null) {
            fallBackToLocal(store, loader, installed, "查不到最新版本");
            return;
        }

        if (isUpToDate(installed, release)) {
            getLogger().info("本地已是最新最热WatchNeko版本：" + installed.version() + "，跳过下载");
            start(store, loader, installed);
            return;
        }

        InstalledArtifact downloaded =
                downloadWithRetry(new ReleaseClient(getLogger()), store, release);
        if (downloaded != null) {
            start(store, loader, downloaded);
            return;
        }

        fallBackToLocal(store, loader, installed, "新版下载失败");
    }

    /**
     * 加载并启用产物的统一出口：加载失败一律关服，产物保留。
     *
     * @param ready 已经确认过身份的产物
     */
    private void start(ArtifactStore store, WatchNekoPluginLoader loader, InstalledArtifact ready) {
        store.keepOnly(ready);

        if (loadAndEnable(loader, ready)) {
            return;
        }

        getLogger().severe("WatchNeko 没能加载起来，没有反作弊就不开服了");
        getLogger().severe("产物保留在 " + ready.path() + "，可据此排查问题");
        getServer().shutdown();
    }

    /** 无法获取最新版时的收尾：有本地产物就照常用，没有就关服。 */
    private void fallBackToLocal(ArtifactStore store, WatchNekoPluginLoader loader,
                                 InstalledArtifact installed, String reason) {
        if (installed == null) {
            getLogger().severe(reason + "，本地也没有可用的 WatchNeko，没有反作弊就不开服了");
            getServer().shutdown();
            return;
        }
        getLogger().warning(reason + "，沿用本地已有的 WatchNeko " + installed.version() + " 开服");
        start(store, loader, installed);
    }

    /**
     * 清掉上次加载留下的临时文件。
     *
     * <p>Windows 上被加载的 jar 锁定到进程退出，加载完当场删不掉，只能等下次开服。
     * 后缀不是 {@code .jar}，服务端不会把它当插件扫到，留着也不会出问题，只是不干净。
     */
    private void cleanupLeftovers(Path pluginsDirectory) {
        try {
            Files.deleteIfExists(pluginsDirectory.resolve(WATCHNEKO + LOADING_SUFFIX));
        } catch (IOException e) {
            getLogger().warning("清理上次的临时文件失败：" + e.getMessage());
        }
    }

    /**
     * 把旧版本留在本插件数据目录里的 WatchNeko 配置搬到 {@code plugins/WatchNeko}。
     *
     * <p>以前的版本从子目录加载，WatchNeko 的配置就落在
     * {@code plugins/WatchNekoLoader/WatchNeko}。新版本从 {@code plugins/} 根层加载，
     * 配置会在 {@code plugins/WatchNeko}——不搬的话用户改过的东西看起来就丢了。
     *
     * <p>目标已存在时一律以目标为准，不动旧的，避免覆盖用户最新改的配置。
     */
    private void migrateLegacyConfig(Path pluginsDirectory) {
        Path legacy = getDataFolder().toPath().resolve(WATCHNEKO);
        Path target = pluginsDirectory.resolve(WATCHNEKO);
        if (!Files.isDirectory(legacy) || Files.exists(target)) {
            return;
        }
        try {
            Files.move(legacy, target, StandardCopyOption.REPLACE_EXISTING);
            getLogger().info("把 WatchNeko 配置从旧位置搬到 " + target);
        } catch (IOException e) {
            getLogger().warning("搬运旧配置失败（" + legacy + "）：" + e.getMessage());
        }
    }

    /**
     * 服务端已经自己加载了 WatchNeko 时，放弃接管。
     *
     * <p>这只会发生在用户手动往 {@code plugins/} 根层放了一份 WatchNeko 的 jar：那种文件
     * 在本插件运行之前就被服务端扫描并加载了。此时再加载一份会撞插件名。
     *
     * @return 是否因此跳过了后续全部逻辑
     */
    private boolean refuseIfAlreadyLoadedByServer() {
        Plugin loaded = getServer().getPluginManager().getPlugin(WATCHNEKO);
        if (loaded == null) {
            return false;
        }
        getLogger().warning("WatchNeko 已经被服务端自己加载了（"
                + loaded.getDescription().getFullName() + "）");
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
                    // 认不出是什么东西：删掉，别留个坏文件下次又被扫到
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
     * <p>加载用的文件必须在 {@code plugins/} 根层，但后缀不能是 {@code .jar}，
     * 详见 {@link #LOADING_SUFFIX}。服务端的插件管理器只认 {@code .jar}，
     * 所以这里直接调用 {@code JavaPluginLoader} 再自己登记，见 {@link WatchNekoPluginLoader}。
     *
     * <p>目标插件在 onLoad / onEnable 里抛的任何东西都不该把加载器一起带走，但也绝不能吞掉：
     * 加载失败意味着服务端即将在无防护状态下运行，这个结果由调用方处理。
     *
     * @return 是否成功加载并启用
     */
    private boolean loadAndEnable(WatchNekoPluginLoader loader, InstalledArtifact artifact) {
        Path staging = null;
        try {
            staging = stageForLoading(artifact);
            getLogger().info("正在加载最新最热WatchNeko");
            Plugin plugin = loader.load(staging);
            plugin.onLoad();
            getServer().getPluginManager().enablePlugin(plugin);
            return true;
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "WatchNeko 加载失败", e);
            return false;
        } finally {
            discardStaging(staging);
        }
    }

    /** 把产物复制到 {@code plugins/} 根层一个非 {@code .jar} 后缀的文件里，用于加载。 */
    private Path stageForLoading(InstalledArtifact artifact) throws IOException {
        Path staging = resolvePluginsDirectory().resolve(WATCHNEKO + LOADING_SUFFIX);
        Files.deleteIfExists(staging);
        Files.copy(artifact.path(), staging, StandardCopyOption.REPLACE_EXISTING);
        return staging;
    }

    /** 加载完就删临时文件；删不掉（Windows 文件被占用）留给下次启动清理。 */
    private void discardStaging(Path staging) {
        if (staging == null) {
            return;
        }
        try {
            Files.deleteIfExists(staging);
        } catch (IOException ignored) {
            // 下次启动的 onEnable 开头会再清一遍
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
