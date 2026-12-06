# Scrcpy Android 中文定制版

[![build](https://github.com/xcgit/scrcpy-android-cn/actions/workflows/build.yml/badge.svg)](https://github.com/xcgit/scrcpy-android-cn/actions/workflows/build.yml)
[![release](https://img.shields.io/github/v/release/xcgit/scrcpy-android-cn?label=release)](https://github.com/xcgit/scrcpy-android-cn/releases/latest)
[![license](https://img.shields.io/github/license/xcgit/scrcpy-android-cn)](LICENSE)

> **⚠️ APK 仅通过本仓库的 GitHub Releases 分发，未经 Google Play 或任何应用商店审核。** 这是一个具备投屏、模拟触控与文件读写能力的高权限工具，签名校验与安全性评估需由使用者自行完成。详见[分发渠道与风险提示](#分发渠道与风险提示)。

一个跑在 Android 手机上的 **scrcpy 客户端**：用一台手机（控制端）去投屏并操作另一台 Android 手机（被控端），走 ADB over TCP / 无线调试，不需要 root，被控端也不用常驻任何东西。

本仓库是 **Scrcpy Android v3.5.7 源码的修改版**，由个人维护，主要做了三件事：**中文化**、**把它当无屏被控机远程运维工具来用**（文件管理、下载管理、断线自动重连）。

- **版本：** `3.5.7`（`versionCode` 86）
- **控制端要求：** Android 8.0（API 26）及以上
- **编译 SDK：** Android 16（API 36）
- **服务端：** 官方未修改的 [scrcpy](https://github.com/Genymobile/scrcpy) **5.0.1** server
- **许可：** [Apache-2.0](LICENSE)

> **免责声明**
> 本项目是独立的开源客户端，**与 Genymobile、Romain Vimont、Google LLC 无任何隶属、背书或赞助关系**。Android 是 Google LLC 的商标，scrcpy 是 Genymobile 的项目名，本项目只是兼容其协议。
> 本软件**仅供操作你自己的设备，或在对方明确知情并同意的前提下使用**。用于远程协助诈骗、窃取他人信息等行为违反法律，与本项目作者无关。
> **完整免责条款见文末「[免责声明](#免责声明)」，使用前请务必阅读。**

## 这个修改版做了什么

上游功能已经非常全（详细的英文功能清单见 [docs/UPSTREAM_README.md](docs/UPSTREAM_README.md)），下面只列本仓库的改动。

### 中文化

界面全量简体中文，中英文资源分开维护（`values-zh-rCN/`），跟随系统语言切换。

### 独立的文件管理

投屏界面的设备卡片上多一个「文件管理」入口，**不投屏也能单独用**，适合只想拿文件、不想把画面推过来的场景。

- 走 `/sdcard` 浏览，目录大小用 `stat` 取真实值（早期版本显示 0 B 就是拿 `ls` 猜的）
- 超长文件名自动换行，不省略、不截断
- 文件名里的 ANSI 颜色码已清理，不会显示成 `[1;34mDownload`
- **上传**：从控制端选文件推到被控端任意目录
- **长按多选**：批量下载、移动、重命名、批量删除；删除前会确认，文件夹额外警告「会连里面的内容一起删」
- 行内不再放删除图标——右滑列表时手指擦到一次就是不可恢复的删除，现在删除只能走「长按 → 底部删除 → 确认」

### 下载管理与断点续传

这是最花力气的一块，因为无屏被控机上动辄几个 GB 的文件，断一次就从头再来是不可接受的。

- 每个下载任务**存进应用私有数据**，杀进程、重启手机都还在
- 文件管理页右上角**下载图标 + 数字角标**（未完成任务数），点进去是下载管理
- **断点续传**：从已落盘的字节处接着拉；偏移量以本地文档实际大小为准，不信记录值（provider 缓冲会让它落后几百 KB，照记录续传会写重）
- **续传后校验**：续传过的文件用 SHA-256 与设备端 `sha256sum` 比对；没断过的只比大小
- **断线重连后自动继续**：因为掉线停下的任务，重新连上设备会自己接着下；手动暂停的不会自己跑
- **后台下载**：前台服务 + WakeLock + WifiLock，锁屏、切应用不中断；通知栏显示百分比、已传/总量、速度、剩余时间
- 失败原因写清楚：连接中断 / 存储空间不足 / 设备拒绝访问，点「继续下载」从失败那一字节接着来

### 断线自动重连

- **新装、新建的设备默认开启**：不用先去设置里找开关
- **之前存过的设备需要手动打开一次**：它的设置里写着「关」，这个值是你自己的选择，代码不去静默改写——早期版本确实做过一次性迁移，但那样会在你主动关掉之后又被改回来，所以撤掉了
- **锁屏、切后台继续重连**：原实现在离开界面时会直接把重连任务取消，这是「断线后总要手点重试」的真正原因
- 节奏：最多 6 次，间隔 1 → 2 → 4 → 8 → 15 → 30 秒，连上并稳定 20 秒后重置计数
- **通知栏交代状态**：断开 →「连接已断开 · 正在重连 …」；连上 →「已重新连接」自动消失；6 次失败 →「点击重试」，点通知回应用
- 重连倒计时界面有「立即重试」，不想等就点

### 单应用窗口（免投屏打开远程 App）

设备卡片上的「单应用」按钮可以先只走 ADB、**不投屏不传画面**地列出远程设备上的第三方应用：应用名由远端 scrcpy server 通过系统 PackageManager 读取（失败时回退为包名），支持搜索、收藏置顶。选中应用后新建一块虚拟屏，只把这个 App 投过来——控制端看到的是一个干净的应用窗口，没有桌面，可以点、滑、打字、返回。

虚拟屏按控制端画面区域定尺寸，旋转、分屏后自动调整；远端不支持 `flex_display` 时自动回退到按控制端计算的固定尺寸。这些覆盖只对当前会话生效，不会改动已保存的画质、端口、自动重连等配置。仅列应用那一步不会建立视频连接。

### 设备信息与电池工具

设备卡片上的「设备信息」按钮同样只走 ADB、**不投屏不传画面**，读回 CPU 使用率、电量、Android 版本、序列号、CPU 制造商与型号，以及存储 / 内存用量和电池温度、电压、健康、充电方式。电池工具可以下发模拟电量与充电来源并一键恢复真实值——注意它只改系统上报的数字，不改真实电池，多数机型需要 root 或 shell 权限，设备拒绝命令时会明确提示。

### 按位数分包

除了四套运行库都带的通用包（约 14 MB），还通过 ABI 拆分出了纯 **64 位**（`arm64-v8a`，约 6.1 MB）和纯 **32 位**（`armeabi-v7a`，约 5.2 MB）两个包。三者功能完全相同、同版本号同签名，可互相覆盖安装。

## 分发渠道与风险提示

> ⚠️ **本项目不走应用商店。** APK 只通过本仓库的 GitHub Releases 直接分发，没有上架 Google Play，也没有上架任何国内应用商店。

这意味着商店本来会替你做的三件事，在这里没有人做：

- **没有商店的签名身份校验**——没人替你确认「这个包确实出自它声称的开发者」
- **没有商店的恶意代码扫描**——没有 Play Protect 之类的自动化安全检测
- **没有商店的人工审核与下架追责**——出问题没有平台兜底

而本应用属于**高权限工具**：它通过 ADB 投屏、模拟触控，并读写被控设备的文件。装在控制端手机上，它有能力连接你指定的任何 ADB 设备、读取和删除那边的文件。**这类应用从非商店渠道安装时，包是否可信必须由你自己判断和承担**——这不是本项目的特殊问题，而是所有侧载高权限应用的共同前提。

### 安装前请自行完成这几步

1. **只从本仓库的 [Releases](https://github.com/xcgit/scrcpy-android-cn/releases) 下载。** 不要用第三方转载、网盘链接、群文件里的副本。远程控制类应用被重新签名、植入后门后再分发的案例很多，而且重新打包后界面和功能看起来一模一样。
2. **核对 SHA-256。** 每个版本的校验值写在 Release 说明和本 README 里，`sha256sum` / `certutil -hashfile` 都能算。对不上就不要装。
3. **核对签名证书。** 本项目的包签名主体为 `CN=ScrcpyRemote`：

   ```bash
   apksigner verify --print-certs your-download.apk   # 需要 Android SDK build-tools
   ```

4. **接受系统提示。** 侧载本来就会弹「未知来源」「可能有害」之类的警告，这是系统的正常反应，不代表这个包有问题；但反过来说，**它也不代表包没问题**。

### 如果你无法自行完成上述评估

**请不要安装。** 一个来源不明的远程控制应用，等于把设备的控制权和文件访问权交给未知第三方。找不到人帮你确认签名和哈希，就不要在主力机上装——尤其不要装到存有账号、验证码、相册的那台手机上。

转发给别人时，请给**本仓库的 Release 链接**，不要转发 APK 文件本身。

## 安装

从 [Releases](https://github.com/xcgit/scrcpy-android-cn/releases/latest) 下载 APK 直接安装。当前最新为 **v3.5.7-cn-device-health**，三个包功能完全一样，只是打包的运行库不同，**按手机的位数挑**：

| 文件 | 位数 | 运行库 | 大小 | 什么时候用 |
|---|---|---|---|---|
| [`scrcpy-client-v3.5.7-cn-device-health-64bit-arm64.apk`](https://github.com/xcgit/scrcpy-android-cn/releases/download/v3.5.7-cn-device-health/scrcpy-client-v3.5.7-cn-device-health-64bit-arm64.apk) | **64 位** | `arm64-v8a` | 6.2 MB | 手机是 64 位（近几年机型基本都是） |
| [`scrcpy-client-v3.5.7-cn-device-health-32bit-armv7.apk`](https://github.com/xcgit/scrcpy-android-cn/releases/download/v3.5.7-cn-device-health/scrcpy-client-v3.5.7-cn-device-health-32bit-armv7.apk) | **32 位** | `armeabi-v7a` | 5.2 MB | 老机器 / 32 位系统 |
| [`scrcpy-client-v3.5.7-cn-device-health-32and64bit-universal.apk`](https://github.com/xcgit/scrcpy-android-cn/releases/download/v3.5.7-cn-device-health/scrcpy-client-v3.5.7-cn-device-health-32and64bit-universal.apk) | **32 + 64 位通用** | 全部四套 | 13.4 MB | 不确定位数，或不想查 |

**不确定就装通用包**，两种运行库都带，装哪台都能跑。

怎么查：设置 → 关于手机 → 处理器 / 芯片，型号里带 `64`、`arm64` 或 `aarch64` 的就是 64 位。

三个包 `versionCode` 均为 86、同一签名证书，**任意两个可互相覆盖安装**，不用卸载、数据保留。签名 `CN=ScrcpyRemote`，APK Signature Scheme v2。

校验值：

```
a84fee0308ce1b1d7a4b1aac0123640bc673b2ad682c212716cb2697947ee469  scrcpy-client-v3.5.7-cn-device-health-64bit-arm64.apk
5691e1c44b1f3756b10682d30c8aed10d9f80a0ad742ec9efcca58d106820ed3  scrcpy-client-v3.5.7-cn-device-health-32bit-armv7.apk
6516bd245aeeb5e10cc52a0ae5eed19edf588ba91a0f2154fb21afcbbd919ece  scrcpy-client-v3.5.7-cn-device-health-32and64bit-universal.apk
```

旧版 v3.5.7-cn-single-app 与 v3.5.7-cn 的三枚资产仍保留在各自 Release 中。

首次连接需要在被控端开启「开发者选项 → 无线调试」，然后用配对码配对。

被控端如果是荣耀 / 华为，锁屏后想保持连接和后台下载，需要在「应用启动管理」里把本应用设为**手动管理**并允许后台活动，否则系统会冻结进程。

## 构建

需要 JDK 17+ 和 Android SDK 36：

```bash
./gradlew assembleRelease \
  -PpublisherName="你的名字" \
  -PpublisherEmail="you@example.com" \
  -PprivacyPolicyUrl="https://example.com/privacy"
```

- 出 32 位 / 分 ABI 的包：加上 `-PabiSplits=true`
- 签名读 `keystore.properties`（模板见 `keystore.properties.example`），该文件与 `*.jks` **已被 `.gitignore` 排除**，不会被提交
- 注意 `assembleLocalRelease` 用的是**调试证书**，只能自己装；对外分发必须用 `assembleRelease`

## 免责声明

**请在使用前完整阅读本节。下载、安装或使用本软件，即视为你已阅读、理解并接受以下全部条款。**

1. **使用范围仅限于自有设备。** 本软件只应用于你本人拥有并有权控制的设备；若用于他人设备，必须事先取得设备持有人的明确知情与明确同意，并由对方在场或可随时终止。
2. **严禁用于任何违法用途。** 包括但不限于：未经授权监控、窥探他人屏幕或操作他人设备；冒充客服、亲友实施「远程协助」类诈骗；窃取账号、验证码、聊天记录、相册等个人信息；绕过设备锁、企业管控或其他安全策略；侵犯他人隐私权、个人信息权益或其他合法权益。
3. **法律责任由使用者自负。** 使用者应自行确保其使用行为符合所在国家或地区的法律法规及监管要求。因下载、安装、使用或分发本软件产生的一切后果与法律责任，由使用者自行承担；本项目的作者与贡献者**不承担任何直接、间接、附带或连带的赔偿责任**，亦不提供任何形式的法律豁免。
4. **按「现状」提供，不作任何担保。** 本软件不保证无缺陷、不保证兼容所有机型与系统版本、不保证连接稳定或数据完整。远程操作、文件传输、批量删除等操作可能导致数据丢失或设备异常，**重要数据请自行提前备份**；因使用本软件造成的数据丢失、设备损坏、业务中断等损失，作者不承担责任。
5. **不收集你的数据。** 本软件不向开发者或任何第三方服务器上传设备信息、画面、文件或使用记录；连接地址、配对信息与下载任务仅保存在你自己的设备上。详见[隐私政策](docs/privacy-policy.html)。
6. **无官方关联。** 本项目与 Genymobile、Romain Vimont、Google LLC 及其他设备厂商均无隶属、合作、背书或赞助关系，详见文首商标说明。
7. **分发限制。** 二次分发须遵守 [Apache-2.0](LICENSE) 并保留署名与免责声明；不得删除本声明，不得以本项目名义暗示官方背书，不得将修改版伪装成原版。
8. **非商店渠道分发，安装风险由使用者承担。** 本软件不经 Google Play 或任何应用商店审核分发，缺少平台侧的签名校验、安全扫描与人工审核环节。使用者应在安装前自行核验安装包来源、SHA-256 校验值与签名证书，并自行评估在一个具备远程控制与文件访问权限的应用上承担的风险。因从非本仓库渠道获取安装包（第三方转载、网盘转存、二次打包等）所导致的篡改、植入、数据泄露或其他损失，与本项目作者无关。
9. **作者有权随时终止或修改本项目。** 包括停止更新、删除仓库或调整许可（已发布版本适用的许可不变）。

> 如果你不同意上述任一条款，请立即停止使用并卸载本软件。

## 许可与归属

- 本仓库的原始代码采用 [Apache License 2.0](LICENSE)
- 修改自 **Scrcpy Android v3.5.7** 源码；上游英文原始说明保留在 [docs/UPSTREAM_README.md](docs/UPSTREAM_README.md)
- 依赖与运行时组件的许可、来源、修改记录见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 [third_party/README.md](third_party/README.md)
- 二次分发请保留 `LICENSE` 与上述声明，**不要暗示 Genymobile 或上游作者为你的版本背书**，也不要用 `scrcpy` 作为你自己的产品名或商标

## 相关文档

- [上游功能全清单（英文）](docs/UPSTREAM_README.md)
- [变更日志](CHANGELOG.md)
- [scrcpy 协议与 server 选项支持对照](docs/SCRCPY_FEATURES.md)
- [隐私政策](docs/privacy-policy.html)
