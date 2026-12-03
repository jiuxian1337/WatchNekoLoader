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

import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPluginLoader;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * 加载一个后缀不是 {@code .jar} 的插件文件，并登记到插件管理器。
 *
 * <p>为什么需要它：服务端的 {@code PluginManager.loadPlugin()} 会先拿文件名去匹配
 * {@code \.jar$}，不匹配就直接返回 null。而 WatchNeko 的加载文件必须在
 * {@code plugins/} 根层、又不能是 {@code .jar}——根层是为了让 Bukkit 把它数据目录算成
 * {@code plugins/WatchNeko}，非 {@code .jar} 是为了不被服务端开服时自动扫描加载。
 *
 * <p>绕法：{@link JavaPluginLoader#loadPlugin(java.io.File)} 本身不检查扩展名，
 * 它只负责建类加载器、实例化插件。直接调用它，再把插件登记进插件管理器的两张表。
 *
 * <p>登记是必须的：{@code enablePlugin()} 会去插件列表里找它，不登记会直接失败；
 * 关服时的 {@code onDisable()} 也依赖这张表。
 */
final class WatchNekoPluginLoader {

    private final Server server;
    private final JavaPluginLoader loader;
    private final Logger logger;

    WatchNekoPluginLoader(Server server, Logger logger) {
        this.server = server;
        this.loader = new JavaPluginLoader(server);
        this.logger = logger;
    }

    /**
     * 加载指定文件并登记到插件管理器。
     *
     * @throws Exception 文件损坏、描述文件不对、或登记失败
     */
    Plugin load(Path file) throws Exception {
        Plugin plugin = loader.loadPlugin(file.toFile());
        if (plugin == null) {
            throw new IllegalStateException("服务端没能识别这个产物");
        }
        register(plugin);
        return plugin;
    }

    /**
     * 把插件登记进 {@code SimplePluginManager} 的 {@code plugins} 与 {@code lookupNames}。
     *
     * <p>这两张表都是 private，Bukkit 没有公开的登记接口——正常的入口
     * {@code loadPlugin()} 顺带完成了登记，我们绕过了它，就得自己补。
     */
    private void register(Plugin plugin) throws ReflectiveOperationException {
        Object manager = server.getPluginManager();

        @SuppressWarnings("unchecked")
        List<Plugin> plugins = (List<Plugin>) field(manager, "plugins");
        @SuppressWarnings("unchecked")
        Map<String, Plugin> lookupNames = (Map<String, Plugin>) field(manager, "lookupNames");

        plugins.add(plugin);
        lookupNames.put(plugin.getDescription().getName().toLowerCase(), plugin);
        logger.fine("已登记 WatchNeko 到插件列表");
    }

    /** 读出实例上的私有字段。 */
    private static Object field(Object target, String name) throws ReflectiveOperationException {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                // 服务端实现类没这个字段时往父类找
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
