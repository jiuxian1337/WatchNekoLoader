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

import java.nio.file.Path;

/**
 * 已经躺在插件目录里的一个 WatchNeko 产物。
 *
 * @param path   文件路径
 * @param version 版本号，取自 jar 内 {@code plugin.yml} 的 {@code version}
 * @param sha256 文件内容的 SHA-256（小写十六进制），
 *               下载时登记的哈希与它一致就说明本地已经是最新版
 */
record InstalledArtifact(Path path, String version, String sha256) {
}
