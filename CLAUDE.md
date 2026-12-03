# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 项目定位

WatchNekoLoader 是一个 Bukkit/Spigot/Paper/Folia 插件，本身不提供任何游戏功能。它在服务端 `onEnable` 期间从**GitHub Releases** 拉取最新版 [WatchNeko](https://github.com/jiuxian1337/WatchNeko) 反作弊，加载并启用它。本体以 `plugins/WatchNekoLoader/WatchNeko-bukkit-<版本>.jar` 常驻，下次开服检查内容哈希决定是否更新；WatchNeko 自己的配置在 `plugins/WatchNeko/`（与单独安装它时一致）。全部逻辑发生在开服过程中，**故意不注册任何命令/监听器/权限**。

## 常用命令

```bash
./gradlew build                  # 编译 + shadowJar + sourcesJar（产物在 build/libs/）
./gradlew shadowJar              # 只打最终 jar：build/libs/WatchNekoLoader-<yy.MM.dd>.jar
./gradlew runServer              # 起本地 Paper 1.8.8 开发服（已自动同意 EULA，-Xmx2G）
./gradlew clean                  # 清理构建产物
```

- 构建产物版本号由 `build.gradle.kts` 用当前日期 `yy.MM.dd` 生成，不是手工维护的版本常量。
- 没有测试目录（`src/test` 不存在）；`testImplementation(spigot-api)` 目前是占位，写测试前需先建目录。
- 编译需要 JDK 21（Gradle toolchain + `options.release = 21`），本机已验证 Zulu 21 可用。

## 架构

`WatchNekoLoaderPlugin` 只做编排，其余按职责分层：

| 类 | 职责 |
|---|---|
| `WatchNekoLoaderPlugin` | `onEnable` 编排：查最新版 → 比对本地内容哈希 → 需要时下载 → 加载启用；失败关服或回退本地产物 |
| `ReleaseClient` | 查最新版：优先 `api.github.com/releases/latest`，限流/失败时退到网页端解析 |
| `ReleaseInfo` | record：`version`、`assetName`、`sha256`（拿不到时 `null`）、`sources` |
| `DownloadSource` | record：一个下载地址 + 展示名（`官方` / 镜像站域名） |
| `SourceRacer` | 只给 `ReleaseClient` 查元数据页用：多来源并发竞争，先返回 200 的胜出 |
| `ArtifactDownloader` | 所有来源并发真下、先下满 1MB 的胜出 → 流式下载 + 边读边算 SHA-256 + 进度条 + 卡死看门狗 |
| `ArtifactStore` | 管理数据目录里的产物 jar：按内容识别、算哈希、清理旧版本与残留 |
| `WatchNekoPluginLoader` | 加载后缀不是 `.jar` 的产物文件（绕开 `PluginManager` 的 `\.jar$` 过滤），并把它登记进插件管理器 |
| `InstalledArtifact` | record：本地产物的 `path`、`version`、`sha256` |

启动时序（`WatchNekoLoaderPlugin.onEnable`）：
1. `cleanupLeftovers()` / `migrateLegacyConfig()` — 清上次的加载临时文件；把旧版留在 `plugins/WatchNekoLoader/WatchNeko/` 的配置搬到 `plugins/WatchNeko/`
2. 服务端已自行加载 WatchNeko（用户手放的 jar）→ 提示后停止接管，不重复加载
3. `ArtifactStore.findInstalled()` — 清残留；按**内容**（`plugin.yml` 的 `name`/`main`）识别数据目录里已有的产物
4. `fetchLatest()` — 本地有可用产物时只查 1 次（查不到就直接用本地的，重试只会拖慢开服）；本地什么都没有才重试 3 次
5. **内容哈希比对**：`release.sha256()` 与本地 SHA-256 相同 → 跳过下载，直接加载（正常开服的主要路径）
6. 否则 `ArtifactDownloader.download()` — 下载到 `plugins/WatchNekoLoader/<asset>.jar`
7. `start()` — 先 `keepOnly()` 清旧版本，再 `loadAndEnable()`；加载失败关服并保留产物
8. 下载失败但本地有产物 → 用本地的开服并警告；本地没有 → 关服

## 版本查询与下载的两条路（改之前务必读完）

网络环境是**中国大陆**，github.com 的实际可达性会出现波动（实测过同一台机器上 43/43 成功、随后 0/12 全部超时，而 `api.github.com` 和 release-assets CDN 仍然正常）。因此设计上做了两层冗余：

**查询**
- 首选 `https://api.github.com/repos/jiuxian1337/WatchNeko/releases/latest`。一次请求同时给出 tag、产物文件名和 `digest`（`sha256:` 前缀需剥掉）。
- 未认证的 API **按 IP 限流 60 次/小时**，共用出口 IP 的服务器很容易撞到 403。撞上就在日志里提示「改用网页端查询」，这是预期路径，不是故障。
- 网页端兜底：`releases.atom` 取 tag，`releases/expanded_assets/<tag>` 取产物名。这两个页面由 github.com 和**每个镜像站**并发请求（`Duration.ZERO` 对冲），谁先回用谁。这条路拿不到哈希，下载时跳过校验并打警告。元数据页不是每个前缀代理都转发，实测 `ghfast.top` / `ghproxy.net` 只给 expanded_assets、`gh-proxy.org` / `gh-proxy.com` 只给 Atom，所以整份列表都要参与竞争。

**下载**
- 来源：`github.com/.../releases/download/<tag>/<asset>` 加上每个镜像站的前缀版本（`前缀 + 官方完整地址`）。
- **选源靠实测下载，不是 ping、不是首包延迟。** `ArtifactDownloader.race()` 让所有来源**同时真下**，谁先下满 `LEAD_BYTES`（1MB）谁继续，其余立刻取消（关流打断其读取线程）。建连快不代表持续带宽高——实测过首包 109ms 却只有 2MB/s、首包 13 秒却有 18MB/s 的镜像，按首包排会选错。
- 赢家已读到的 1MB 就是产物开头，直接写进文件接着下，**不会为选源多下一次**。落败的来源只白下不到 1MB，代价远小于选错线路。
- 正常网络下 1MB 一两百毫秒就能拿到（实测 435ms），整个选源阶段比之前「测 3MB 再仲裁」快得多，不拖慢开服。
- 兜底：`RACE_TIMEOUT`（20s）内没人下满 1MB 就判定全部不可用；已开始收数据但 `RACE_STALL_TIMEOUT`（8s）没动静的来源会被掐掉，避免读取线程干挂（`HttpRequest.timeout` 只管到响应头，管不到 body）。
- 实测（本机 2026-12）：TTFB 和带宽完全不同序——`gh-proxy.com` 首包 109ms/18.8–74MB/s，`ghfast.top` 首包 248ms 但只有 2–6MB/s，`ghproxy.net` 首包 10–13s、带宽 0.4MB/s。**按首包排序会选错**，别改回按延迟排。

**三个必须保留的保护**
- `HttpRequest.timeout` 只管到响应头。收到头之后 body 卡住不动的场景（GFW 典型行为）由 `ArtifactDownloader.StallWatchdog` 兜：30 秒没有新数据就关流抛 `IOException`，交给上层重试。删掉它会让开服无限期挂住。
- 产物名**必须**取自 release 的 asset 名，不能由版本号拼。历史数据里有 tag `26.08.25` 对应文件 `WatchNeko-bukkit-26.08.28.jar`，更早的是 `edgrimac-bukkit-*`。
- 来源并发竞争时，**取消落败来源只能靠关流**，不能 `Thread.interrupt()` 或 `shutdownNow()`：它们的读取线程阻塞在 `read` 上，关流才会立刻抛出并退出；而中断 `HttpClient` 的流读取会把它弄成 `IOException: closed`，如果误伤了刚胜出的连接就白选了（实测踩过）。同理，赢家交接给主线程后要等它的读取线程退出（`awaitReaderExit()`），否则两个线程会同时读同一条流。

## 必须保持的不变量

这些是有意为之的设计决策，改动前先读相关注释与 README：

- **有本地产物时网络故障不能挡开服**：查不到最新版或新版下载失败，只要数据目录里有能用的产物就直接用它开服，只打警告。反作弊在跑，只是可能不是最新——这比服务器起不来好。
- **完全没有可用产物才 fail-closed**：`getServer().shutdown()`，绝不降级为「无防护运行」。加载失败同样关服，并且**保留产物**供排查。
- **`loadPlugin()` 不触发 `onLoad()`**：走这条绕过路径时必须手动调用 `plugin.onLoad()`，否则 WatchNeko 会跳过初始化。删掉这一行是隐蔽的破坏。
- **目标插件的异常不能吞掉也不能外泄**：`loadAndEnable` 内 catch 后返回 `false` 交给调用方关服，但必须打 `SEVERE` 日志。
- **不对用户暴露版本选择**：README 明确拒绝「指定版本」需求，否则又回到「永远用旧版」的老问题。
- **产物识别只看内容，不看文件名**：`ArtifactStore.identify()` 读 jar 内 `plugin.yml` 的 `name`/`main`。上游改过产物命名，按文件名判断会认错。
- **最新版判断用内容哈希**：`release.sha256()` 与本地文件 SHA-256 比对。只有走网页端兜底（拿不到哈希）时才退化为比版本号。
- **常驻产物必须只有一个**：`keepOnly()` 在加载**之前**调用。Windows 上被加载的 jar 锁定到进程退出，加载完再删就删不掉，旧版本会一直堆着。
- **加载文件必须放在 `plugins/` 根层，但后缀不能是 `.jar`**：这是整个设计的关键约束，两个要求互相拉扯，别拆开看。
  - 必须在根层：Bukkit 按「加载文件父目录 + 插件名」算插件数据目录。放子目录会让 WatchNeko 的配置变成 `plugins/WatchNekoLoader/WatchNeko`，用户找不到（实测踩过）。
  - 不能是 `.jar`：服务端开服时先扫 `plugins/*.jar` 并自动加载，那样本插件就没机会查版本、也没机会挑最新那份。
  - 所以用 `WatchNeko.loading`，再走 `WatchNekoPluginLoader` 绕开 `PluginManager` 的 `\.jar$` 过滤，直接调 `JavaPluginLoader.loadPlugin()` 并自己登记进 `plugins` / `lookupNames` 两张表（不登记的话 `enablePlugin()` 找不到它，关服时也不会 `onDisable()`）。
- **不能靠反射改数据目录**：WatchNeko 主类在**构造函数**里就把 `getDataFolder()` 存进了自己的 `GrimPlugin` 包装对象，而构造函数在 `loadPlugin()` 内部就跑完了。加载后再改 Bukkit 字段，它内部早是旧路径了（实测确认）。唯一可靠办法是让 Bukkit 一开始就算对。
- **旧配置要迁移**：早期版本从子目录加载，配置留在 `plugins/WatchNekoLoader/WatchNeko/`。`migrateLegacyConfig()` 把它搬到 `plugins/WatchNeko/`，目标已存在时以目标为准、不覆盖，否则用户升级后改过的配置会丢。

## 构建相关注意点

- **`plugin.yml` 是生成的**，源码里没有该文件。全部元数据（main、apiVersion 1.13、foliaSupported、softDepend 列表）都在 `build.gradle.kts` 的 `bukkit { }` 块里，改元数据去那里改。
- **Gson 被 shadow 并重定位** 到 `cc.watchneko.loader.libs`。原因是部分服务端分支的插件类加载器看不到服务端自带的 Gson，而加载器缺 JSON 库就起不来。新增 `implementation` 依赖时注意打进去会不会与插件环境冲突。Spigot API 是 `compileOnly`，不要改成 `implementation`。
- 仓库地址在 `ReleaseClient` 的 `OWNER` / `REPO`，镜像站列表是同一个类里的 `MIRRORS`——都是 URL 前缀代理，`前缀 + GitHub 原始地址` 就是加速地址。顺序只是并发发起的顺序，**真正的快慢由 `ArtifactDownloader` 实测吞吐决定**，所以不必按首包延迟费心排序。公益站随时会失效，挂了换一个；刷新前先实测，别凭印象加：`ghproxy.homeboyc.cn` 对 releases 直链 403，`gh.zwy.one` / `ghproxy.com` 连接超时或 TLS 失败，`github.akams.cn` 只代理网页路径、直链 404。
- `api.github.com` 不带 `User-Agent` 会直接 403，`ReleaseClient` 与 `SourceRacer` 都已带上。
- `runServer` 固定用 Minecraft 1.8.8 —— 这是 WatchNeko 的主要支持版本，虽然插件 apiVersion 声明为 1.13 且兼容 1.8~1.21。
- `apiVersion = "1.13"`，但代码只用 Java 21 标准库 + Bukkit 基础 API，且 `foliaSupported = true`：改代码时不要引入调度器/主线程假设，也不要调用 Folia 不支持的 API。`SourceRacer` 的线程都是 daemon，不会拖住关服。

## 约定

- 源码、注释、README、提交信息全部使用中文。日志文本是 README 里向用户展示的界面，改动会与文档不一致。
- 每个源文件顶部带 GPL-3.0 版权头与 `SPDX-License-Identifier: GPL-3.0-only`，新建文件需保持一致。
- 文件编码 UTF-8，`.gitattributes` 规定 `gradlew` 用 LF、`*.bat` 用 CRLF、`*.jar` 为 binary。
