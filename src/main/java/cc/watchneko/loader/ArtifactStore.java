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
 * 管理下载下来的那份 WatchNeko 产物。
 *
 * <p>产物存在本插件的数据目录里（{@code plugins/WatchNekoLoader/}），是 {@code .jar}。
 * 不能直接放在服务端的 {@code plugins/} 根层：服务端开服时会先扫描那里的 {@code .jar}
 * 并自动加载，那样本插件就没机会先查版本、也没机会把配置目录指到正确位置了。
 *
 * <p>识别一个文件是不是 WatchNeko 只看<b>内容</b>：读 jar 里的 {@code plugin.yml} 看
 * {@code name} 与 {@code main}。不能看文件名——上游历史上改过产物命名
 * （{@code edgrimac-bukkit-*}、{@code WatchNeko-bukkit-*}），靠文件名判断迟早认错。
 */
final class ArtifactStore {

    /** 下载中的半成品后缀，启动时一律清掉。 */
    static final String PARTIAL_SUFFIX = ".part";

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

    private final Path directory;
    private final Logger logger;

    /** @param directory 本插件的数据目录，产物就放在这里 */
    ArtifactStore(Path directory, Logger logger) {
        this.directory = directory;
        this.logger = logger;
    }

    /**
     * 找出已经下好的 WatchNeko 产物。
     *
     * <p>也清理以前留在 {@code plugins/} 根层的 {@code *.watchneko}
     * （那个后缀是早期版本用的，现在已经不用了）。
     *
     * @param pluginsDirectory 服务端插件目录，用来清理旧布局留下的文件
     * @return 可复用的产物，没有时返回 {@code null}
     */
    InstalledArtifact findInstalled(Path pluginsDirectory) {
        deletePartials();
        removeLegacyLayout(pluginsDirectory);

        InstalledArtifact found = null;
        for (Path candidate : listFiles(directory, JAR_SUFFIX)) {
            InstalledArtifact artifact = identify(candidate);
            if (artifact == null) {
                continue;
            }
            found = found == null ? artifact : preferred(found, artifact);
        }
        return found;
    }

    /** 下载目标：数据目录里一个固定名字的 jar，版本信息从文件内容读。 */
    Path targetFor(String assetName) {
        return directory.resolve(fileName(assetName));
    }

    /** 上游产物名原样用作文件名，但强制以 {@code .jar} 结尾。 */
    private static String fileName(String assetName) {
        return assetName.toLowerCase(Locale.ROOT).endsWith(JAR_SUFFIX)
                ? assetName
                : assetName + JAR_SUFFIX;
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
     * 只保留正在用的那一份，删掉旧版本和其他残留。
     *
     * <p>必须在加载之前调用：Windows 上被加载的 jar 会锁定到进程退出，之后再也删不掉。
     * 只删内容认得出是 WatchNeko 的 jar；认不出的不碰。
     */
    void keepOnly(InstalledArtifact keep) {
        for (Path candidate : listFiles(directory, JAR_SUFFIX)) {
            if (candidate.equals(keep.path())) {
                continue;
            }
            if (identify(candidate) == null) {
                continue;
            }
            deleteQuietly(candidate);
        }
    }

    /**
     * 清掉早期版本留在 {@code plugins/} 根层的 {@code *.watchneko}，并把其中的产物搬回数据目录。
     *
     * <p>那个布局是错的：文件看着在插件目录里，实际还是从子目录加载，配置目录也没变。
     * 用户升级上来时这些文件还在，搬回来复用，省得重下一遍。
     */
    private void removeLegacyLayout(Path pluginsDirectory) {
        if (pluginsDirectory == null || !Files.isDirectory(pluginsDirectory)) {
            return;
        }
        for (Path legacy : listFiles(pluginsDirectory, ".watchneko")) {
            InstalledArtifact artifact = identify(legacy);
            if (artifact == null) {
                deleteQuietly(legacy);
                continue;
            }
            Path target = targetFor(legacy.getFileName().toString().replace(".watchneko", JAR_SUFFIX));
            try {
                InstalledArtifact existing = Files.exists(target) ? identify(target) : null;
                if (existing != null && existing.version().compareTo(artifact.version()) >= 0) {
                    deleteQuietly(legacy);
                    continue;
                }
                Files.createDirectories(directory);
                Files.move(legacy, target, StandardCopyOption.REPLACE_EXISTING);
                logger.info("把以前放在插件目录里的 WatchNeko 搬回数据目录：" + target.getFileName());
            } catch (IOException e) {
                logger.warning("搬运旧产物失败（" + legacy.getFileName() + "）：" + message(e));
            }
        }
    }

    private void deletePartials() {
        for (Path partial : listFiles(directory, PARTIAL_SUFFIX)) {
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

    private List<Path> listFiles(Path path, String suffix) {
        List<Path> result = new ArrayList<>();
        if (path == null) {
            return result;
        }
        File[] files = path.toFile().listFiles();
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
     * <p>内容哈希相同说明是同一个文件的两个副本，留哪份都一样；内容不同才按版本号取新的。
     */
    private static InstalledArtifact preferred(InstalledArtifact left, InstalledArtifact right) {
        if (!left.sha256().equalsIgnoreCase(right.sha256())) {
            return right.version().compareTo(left.version()) > 0 ? right : left;
        }
        return right.version().compareTo(left.version()) > 0 ? right : left;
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
