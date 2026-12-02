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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 管理插件目录里那份常驻的 WatchNeko 产物。
 *
 * <p>产物放在服务端的 {@code plugins/} 下、以 {@value #SUFFIX} 结尾，故意<b>不是</b>
 * {@code .jar}：服务端开服时会自己扫描插件目录里的 {@code .jar} 并加载，而这份文件
 * 必须等本插件查完版本后才能决定加不加载。用别的后缀既让服务端跳过它，又让文件留在
 * 插件目录里、下次开服直接被复用。
 *
 * <p>识别一个文件是不是 WatchNeko 只看<b>内容</b>：读 jar 里的 {@code plugin.yml} 看
 * {@code name} 与 {@code main}。不能看文件名——上游历史上改过产物命名
 * （{@code edgrimac-bukkit-*}、{@code WatchNeko-bukkit-*}），靠文件名判断迟早认错。
 */
final class ArtifactStore {

    /** 常驻产物的后缀。不是 {@code .jar}，服务端不会自动加载它。 */
    static final String SUFFIX = ".watchneko";

    /** 下载中的半成品后缀，启动时一律清掉。 */
    static final String PARTIAL_SUFFIX = ".part";

    /**
     * 加载时临时副本的文件名。
     *
     * <p>副本必须是 {@code .jar}（服务端的插件加载器只认这个后缀），但<b>绝不能</b>放在
     * 插件目录根层：Windows 上被加载的 jar 在进程内一直锁着、删不掉，而服务端下次开服
     * 又会先扫描根层的 {@code .jar} 并自动加载它——那样就会一直用旧版本。
     *
     * <p>所以副本放在本插件的数据目录（插件目录的子目录）里：服务端不扫描子目录，
     * 残留即使删不掉也不会被自动加载，下次启动覆盖即可。这也定了 WatchNeko 的数据目录为
     * {@code plugins/WatchNekoLoader/WatchNeko}，与以往版本一致，用户已有的配置不会丢。
     */
    private static final String STAGING_NAME = "WatchNeko-staging.jar";

    private static final String PLUGIN_NAME = "WatchNeko";

    private static final Pattern YAML_NAME =
            Pattern.compile("(?m)^name\\s*:\\s*[\"']?([^\"'\\r\\n]+?)[\"']?\\s*$");
    private static final Pattern YAML_VERSION =
            Pattern.compile("(?m)^version\\s*:\\s*[\"']?([^\"'\\r\\n]+?)[\"']?\\s*$");
    private static final Pattern YAML_MAIN =
            Pattern.compile("(?m)^main\\s*:\\s*[\"']?([^\"'\\r\\n]+?)[\"']?\\s*$");

    /** WatchNeko 的主类都在这个包下，名字检查失效时用它兜底。 */
    private static final String MAIN_PACKAGE = "cc.watchneko.";

    private static final String JAR_SUFFIX = ".jar";

    private final Path pluginsDirectory;
    private final Path stagingDirectory;
    private final Logger logger;

    /**
     * @param pluginsDirectory 服务端的插件目录，常驻产物放这里
     * @param stagingDirectory 放加载用临时副本的目录，传本插件的数据目录。
     *                         必须是插件目录的子目录，服务端不会扫描它，崩溃残留不会被自动加载
     */
    ArtifactStore(Path pluginsDirectory, Path stagingDirectory, Logger logger) {
        this.pluginsDirectory = pluginsDirectory;
        this.stagingDirectory = stagingDirectory;
        this.logger = logger;
    }

    /**
     * 找出插件目录里已有的 WatchNeko 产物，顺带把以前版本留在插件数据目录里的 jar 搬过来。
     *
     * @param legacyDirectory 旧版本下载产物用的数据目录；不存在就跳过迁移
     * @return 可复用的产物，没有时返回 {@code null}
     */
    InstalledArtifact findInstalled(Path legacyDirectory) {
        clearStaging();
        deletePartials();
        migrateLegacy(legacyDirectory);

        InstalledArtifact found = null;
        for (Path candidate : listFiles(SUFFIX)) {
            InstalledArtifact artifact = identify(candidate);
            if (artifact == null) {
                // 损坏或不是 WatchNeko：不删（可能是用户放的），但也不当产物用。
                // 下载时同名文件会被覆盖，所以这不会让坏文件一直挡着更新
                logger.warning("跳过无法识别或已损坏的产物：" + candidate.getFileName());
                continue;
            }
            found = found == null ? artifact : preferred(found, artifact);
        }
        return found;
    }

    /** 下载目标：插件目录下以 {@value #SUFFIX} 结尾的常驻文件，文件名沿用上游产物名。 */
    Path targetFor(String assetName) {
        String base = assetName.toLowerCase(Locale.ROOT).endsWith(JAR_SUFFIX)
                ? assetName.substring(0, assetName.length() - JAR_SUFFIX.length())
                : assetName;
        return pluginsDirectory.resolve(base + SUFFIX);
    }

    /** 读取一个文件的信息；它不是 WatchNeko 或读不出来时返回 {@code null}。 */
    InstalledArtifact identify(Path file) {
        try (JarFile jar = new JarFile(file.toFile())) {
            String description = readPluginYml(jar);
            if (description == null || !isWatchNeko(description)) {
                return null;
            }
            return new InstalledArtifact(file, readVersion(description), sha256(file));
        } catch (Exception e) {
            // 不是 zip、读不了、被占用——都说明它不能当产物用
            return null;
        }
    }

    /**
     * 为加载准备一个 {@code .jar} 副本。
     *
     * <p>服务端的插件加载器只认 {@code .jar} 后缀，所以常驻产物不能直接交给它。
     * 优先建硬链接（不占额外空间，内容与常驻文件是同一份），不支持时退回复制。
     *
     * <p>副本放在本插件的数据目录里，也就是 {@code plugins/WatchNekoLoader/}：
     * 服务端不会扫描该子目录，所以副本即使因为被占用而删不掉，也不会在下次开服时
     * 被当成插件自动加载。也正因为如此，WatchNeko 的数据目录是
     * {@code plugins/WatchNekoLoader/WatchNeko}，与以往版本保持一致。
     */
    Path prepareForLoading(InstalledArtifact artifact) throws IOException {
        Files.createDirectories(stagingDirectory);
        Path staging = stagingDirectory.resolve(STAGING_NAME);
        Files.deleteIfExists(staging);
        try {
            Files.createLink(staging, artifact.path());
        } catch (IOException | UnsupportedOperationException e) {
            Files.copy(artifact.path(), staging, StandardCopyOption.REPLACE_EXISTING);
        }
        return staging;
    }

    /** 加载完就删掉临时副本；删不掉（Windows 上文件被占用）留给下次启动清理。 */
    void discardStaging(Path staging) {
        try {
            Files.deleteIfExists(staging);
        } catch (IOException ignored) {
            // 下次启动的 clearStaging() 会再清一遍
        }
    }

    /**
     * 只保留正在用的那一份，删掉旧版本和其他残留。
     *
     * <p>必须在加载之前调用：Windows 上被加载的 jar 会锁定到进程退出，之后再也删不掉。
     * 只删内容认得出是 WatchNeko 的同后缀文件；认不出的不碰。
     */
    void keepOnly(InstalledArtifact keep) {
        for (Path candidate : listFiles(SUFFIX)) {
            if (candidate.equals(keep.path())) {
                continue;
            }
            if (identify(candidate) == null) {
                continue;
            }
            deleteQuietly(candidate);
        }
    }

    /** 把以前留在数据目录里的产物搬到插件目录，文件名换成 {@value #SUFFIX} 后缀。 */
    private void migrateLegacy(Path legacyDirectory) {
        if (legacyDirectory == null || !Files.isDirectory(legacyDirectory)) {
            return;
        }
        for (Path legacy : listFiles(legacyDirectory, JAR_SUFFIX)) {
            InstalledArtifact artifact = identify(legacy);
            if (artifact == null) {
                continue;
            }
            Path target = targetFor(legacy.getFileName().toString());
            try {
                // 两边都有时留版本新的那份，别用旧文件盖掉刚下好的新版
                InstalledArtifact existing = Files.exists(target) ? identify(target) : null;
                if (existing != null && existing.version().compareTo(artifact.version()) >= 0) {
                    deleteQuietly(legacy);
                    continue;
                }
                Files.move(legacy, target, StandardCopyOption.REPLACE_EXISTING);
                logger.info("把以前下载的 WatchNeko 从数据目录搬到插件目录：" + target.getFileName());
            } catch (IOException e) {
                logger.warning("搬运旧产物失败（" + legacy.getFileName() + "）：" + message(e));
            }
        }
    }

    /**
     * 清掉上次加载留下的临时副本。副本在插件目录的子目录里，不会被服务端自动加载，
     * 但 Windows 上被锁住时删不掉，下次启动得再补一遍。
     */
    void clearStaging() {
        if (Files.isDirectory(stagingDirectory)) {
            deleteQuietly(stagingDirectory.resolve(STAGING_NAME));
        }
        // 旧版本用过带前缀的命名，一并清掉
        File[] files = stagingDirectory.toFile().listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isFile() && file.getName().startsWith("staging-")
                    && file.getName().endsWith(JAR_SUFFIX)) {
                deleteQuietly(file.toPath());
            }
        }
    }

    private void deletePartials() {
        for (Path partial : listFiles(SUFFIX + PARTIAL_SUFFIX)) {
            deleteQuietly(partial);
        }
    }

    private static boolean isWatchNeko(String description) {
        Matcher name = YAML_NAME.matcher(description);
        if (name.find() && PLUGIN_NAME.equalsIgnoreCase(name.group(1).trim())) {
            return true;
        }
        // 名字对不上时再看主类，防止上游某次改过 plugin.yml 的 name
        Matcher main = YAML_MAIN.matcher(description);
        return main.find() && main.group(1).trim().startsWith(MAIN_PACKAGE);
    }

    private static String readVersion(String description) {
        Matcher version = YAML_VERSION.matcher(description);
        return version.find() ? version.group(1).trim() : "未知";
    }

    private static String readPluginYml(JarFile jar) throws IOException {
        JarEntry entry = jar.getJarEntry("plugin.yml");
        if (entry == null) {
            return null;
        }
        try (InputStream in = jar.getInputStream(entry)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private List<Path> listFiles(String suffix) {
        return listFiles(pluginsDirectory, suffix);
    }

    private static List<Path> listFiles(Path directory, String suffix) {
        List<Path> result = new ArrayList<>();
        if (directory == null) {
            return result;
        }
        File[] files = directory.toFile().listFiles();
        if (files == null) {
            return result;
        }
        for (File file : files) {
            if (file.isFile() && file.getName().endsWith(suffix)) {
                result.add(file.toPath());
            }
        }
        return result;
    }

    /**
     * 同时存在多份 WatchNeko 产物时优先用哪一份。
     *
     * <p>内容哈希相同说明是同一个文件的两个副本，留哪份都一样——这时保留文件名里带自己
     * 版本号的那份（{@code WatchNeko-bukkit-26.10.31.watchneko} 优于手抄出来的别的名字），
     * 用户在插件目录里一眼就能认出这是什么版本。内容不同才按版本号取新的。
     */
    private static InstalledArtifact preferred(InstalledArtifact left, InstalledArtifact right) {
        if (!left.sha256().equalsIgnoreCase(right.sha256())) {
            return right.version().compareTo(left.version()) > 0 ? right : left;
        }
        boolean leftNamed = namesVersion(left);
        boolean rightNamed = namesVersion(right);
        if (leftNamed != rightNamed) {
            return leftNamed ? left : right;
        }
        // 都符合或都不符合时，版本号大的那个更可能是正主
        return right.version().compareTo(left.version()) > 0 ? right : left;
    }

    /** 文件名里是否写着自己的版本号。 */
    private static boolean namesVersion(InstalledArtifact artifact) {
        return artifact.version() != null
                && artifact.path().getFileName().toString().contains(artifact.version());
    }

    /** 流式算 SHA-256：产物十几 MB，不能整个读进内存。 */
    static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("缺少 SHA-256 实现", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            logger.warning("删除残留文件失败（" + file.getFileName() + "）：" + message(e));
        }
    }

    private static String message(Throwable error) {
        String text = error.getMessage();
        return text != null ? text : error.getClass().getSimpleName();
    }
}
