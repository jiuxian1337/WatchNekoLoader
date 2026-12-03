<div align="center">

# WatchNekoLoader

**每次开服，自动用上最新的反作弊。**

你什么都不用做。把文件放进服务器，以后每次开服它都会自己检查 [WatchNeko 的 GitHub Releases](https://github.com/jiuxian1337/WatchNeko/releases) 上有没有新版，有就换掉旧的。反作弊本体就放在 `plugins/` 里，一直留着。

[![Java](https://img.shields.io/badge/Java-21%2B-orange?logo=openjdk&logoColor=white)](https://adoptium.net/)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.8%20~%201.21-green)](https://www.spigotmc.org/)
[![Folia](https://img.shields.io/badge/Folia-supported-blueviolet)](#常见问题)
[![Release](https://img.shields.io/github/v/release/jiuxian1337/WatchNekoLoader?color=brightgreen&label=release)](https://github.com/jiuxian1337/WatchNekoLoader/releases)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)

</div>

---

## 它是干什么的

反作弊这个插件很特殊：**它必须一直是最新的才有用。**

别的插件落后几个版本，无非是少几个功能。反作弊落后几个版本，意味着已经有人找到了绕过它的办法——而你可能完全不知道。所以反作弊的作者更新得很勤，几乎每周都有新版本。

问题是，手动更新一次很麻烦：打开官网、找到最新版、下载、关服、删掉旧的、放进新的、再开服。做一次还行，每周做一次，大多数人就不做了。**于是很多服务器的反作弊，从装上那天起就再没更新过。**

这个插件就是为了解决这件事。装上它以后，更新反作弊这件事你彻底不用管了。

## 安装

只做三步：

**第一步**：从 [Releases](https://github.com/jiuxian1337/WatchNekoLoader/releases) 页面下载文件名以 `WatchNekoLoader-` 开头的那个 jar 文件

**第二步**：把这个 jar 文件放进服务器的 `plugins` 文件夹里（和你的其他插件放在一起）

**第三步**：重启服务器

就这些。没有配置文件要改，也不需要你去官网下载任何东西。

> 📺 **更喜欢看视频？** B 站有完整教程，[点这里](https://www.bilibili.com/video/BV1pZa46cE81) 直接看。

> ⚠️ **注意**：你的服务器需要 **Java 21 或更高版本**。如果开服时报错说 Java 版本太低，去 [这里](https://adoptium.net/) 下载新版 Java 装上即可。

## 装好之后会发生什么

每次开服，你都会在控制台里看到这样的画面：

**已经是最新版**（大多数时候都是这样，不下载，一两秒就好）：

```log
[WatchNekoLoader] 已获取到最新最热WatchNeko版本：26.10.31
[WatchNekoLoader] 本地已是最新最热WatchNeko版本：26.10.31，跳过下载
[WatchNekoLoader] 正在加载最新最热WatchNeko
```

**有新版**（几条线路同时开下，谁先下完 1MB 谁继续）：

```log
[WatchNekoLoader] 已获取到最新最热WatchNeko版本：26.10.31
[WatchNekoLoader] 准备开始下载最新最热WatchNeko
[WatchNekoLoader] 选定的下载源：gh-proxy.com（先下满 1MB，用时 435ms）
[WatchNekoLoader] 下载中 [########------------] 40% (3.8/9.4MB)
[WatchNekoLoader] SHA-256 校验通过：6f4b06e9...
[WatchNekoLoader] 下载完成，共 10223831 字节（来源：gh-proxy.com），已保存到 WatchNeko-bukkit-26.10.31.jar
[WatchNekoLoader] 正在加载最新最热WatchNeko
```

看到提示正在加载，就说明成功了。整个过程通常只要几秒钟，你不需要做任何操作。

### 文件都在哪

下表说明了两个目录的不同用途，把反作弊本体和它的配置文件分开存放，互不干扰：

| 位置 | 内容 |
|---|---|
| `plugins/WatchNekoLoader/` | 下载下来的反作弊本体 `WatchNeko-bukkit-<版本>.jar` |
| `plugins/WatchNeko/` | 反作弊自己的配置：`config.yml`、`messages.yml` 等 |

配置那套文件跟 WatchNeko 单独装在服务器里时**完全一样**、也在同一个位置，所以你以前调过的 `plugins/WatchNeko/config.yml` 会原样继续生效，不用改。本体放在加载器自己的目录里，是为了让本插件能先查版本再决定加载哪一份——如果把它放在 `plugins/` 根层，服务器开服时会抢在本插件之前把它加载掉，那就没法自动更新了。

> 加载过程中 `plugins/` 里会短暂出现一个 `WatchNeko.loading` 文件，那是加载用的临时副本，每次开服自动清理，不会堆积。别去动它。

## 如果下载失败了

每次开服只查一次有没有新版，查完就知道要不要下载。

**下载失败但本地已经有一份能用**：直接用它开服，只会在控制台里留一条警告——网络问题不该让服务器起不来。

**本地没有能用的，又下不下来**：会重试 3 次（间隔 2 秒），还不行就**关服，不会启动**。

下载成功但反作弊没能装起来（比如文件本身有问题），结果也一样——**关服，不会硬着头皮开着**。这种情况下下载的文件会保留下来，方便你查原因。

这些都是故意这么设计的——没有反作弊就不开服，总比开一个没有防护、可能被人随便破坏的服务器要好。遇到这种情况，检查一下服务器能不能正常上网，然后重新开服就行。

## 常见问题

**我需要先装 WatchNeko 吗？**
不需要。你只要装这一个插件就够了，WatchNeko 本体由它自动下载。

**以后更新 WatchNeko 要做什么？**
什么都不用做。每次开服都是最新的。

**下载下来的文件放在哪？会不会越堆越多？**
本体放在 `plugins/WatchNekoLoader/` 里，名字是 `WatchNeko-bukkit-<版本>.jar`，会一直留着给下次开服用。换新版时旧的那份自动删掉，所以永远只有一份，不会越堆越多。它的配置在 `plugins/WatchNeko/`，跟单独安装 WatchNeko 时一样。

**我调过的 `plugins/WatchNeko/config.yml` 还在吗？**
在。配置就在 `plugins/WatchNeko/`，位置和单独安装 WatchNeko 时相同。如果你是从很老的版本升级上来的（那时配置在 `plugins/WatchNekoLoader/WatchNeko/`），开服时会自动搬到 `plugins/WatchNeko/`，不会丢。

**`plugins/WatchNekoLoader/` 里那个 jar 是病毒吗？为什么要留着？**
不是，它就是 WatchNeko 本体。留着是为了下次开服不用重新下载。别手动改文件名，改了会认不出来、重新下一份。

**能不能让它用指定的某个版本？**
不能。如果允许指定版本，就又会回到「一直用旧版本」的老问题上，那这个插件就白做了。

**我自己在 `plugins/` 里放了 WatchNeko 的 jar，会怎么样？**
服务器会先把那个 jar 自己加载了，本插件随后会发现这一点并停止接管，只打几条提示。想让本插件自动更新，删掉那个 jar 再开服就行。

**支持哪些服务器？**
Spigot、Paper 以及它们的分支都支持，Folia 也支持。Minecraft 1.8 到 1.21 都可以。如果你装的其他插件比较多，也不用担心冲突。

**官网打不开怎么办？**
反作弊直接从 GitHub Releases 下载，同时也会走多个镜像加速站。下载时会让几条线路**同时开下**，谁先下完 1MB 就继续走谁，其余立刻取消——不是按顺序试，也不是按 ping 或首包延迟猜，而是看实际下得多快。全都连不上时，本地已有能用的版本就直接用它开服；本地没有才会重试 3 次后关服，等网络恢复再开服就好。

## 还是没弄好？

**加 QQ 群，直接问人：**

👉 [点击链接加入群聊【WatchNeko】](https://qm.qq.com/q/3f4Touszsc)

装不上、报错看不懂、不确定该怎么做，都可以进群问。想先自己看看也行，这里有视频教程：

📺 **《[免费开源] WatchNeko 反作弊使用教程》** → [B 站观看](https://www.bilibili.com/video/BV1pZa46cE81)

## 相关项目

| 项目 | 说明 |
|---|---|
| [WatchNeko](https://github.com/jiuxian1337/WatchNeko) | 反作弊本体，本插件自动下载的就是它 |
| [WatchNeko Releases](https://github.com/jiuxian1337/WatchNeko/releases) | 下载来源，每次开服都从这里的「最新版本」取 |

## 许可

本项目使用 **GPL-3.0** 许可证，全文见 [LICENSE](LICENSE)。

版权所有者：**jiuxian1337**（`P01_4rU5er`）

简单说：你可以免费使用、修改、分享它，怎么用都行；但如果你改了它再发布出去，你必须同样公开你的修改，并保留原有的版权声明。WatchNeko 本体和它上游的 Grim 也都是 GPL-3.0，这里保持一致。
