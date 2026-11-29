# 影匣 FilmBox

一个给自己用的 Android 影视播放器：聚合搜索、在线播放、下载、投屏，再加一个真正能放心用的私密空间。
手机、平板、电视盒子都能用，最低支持 Android 5.0。

> 影匣本身不提供任何影视内容，也不内置片源。所有片源都由使用者自己添加，请只添加你有权访问的内容，并遵守当地法律法规。

---

## 为什么写它

市面上的壳子要么广告多，要么私密功能只是"藏个文件夹"，要么老电视盒子跑不动。
影匣想做到三件事：**打开就能看、广告尽量少、私密空间是真加密**。安装包精简版只有约 4.4MB。

## 功能

### 找片与播放
- **聚合搜索**：多个片源并发搜索（12 路，单站 10 秒超时），同名同年份的结果合并成一张卡，默认进最稳的那个源。
- **片源健康分**：按成功率和耗时打分并持久化，片源管理页红黄绿一眼看清。
- **TVBox / 影视仓配置直接导入**：支持带注释 JSON、Base64 伪装、多仓 `urls`；type 0/1/4 站点、JSON 解析和网页解析、`flags` 线路规则。（type 3 爬虫暂不支持）
- **双内核**：完整版 ExoPlayer + VLC，rmvb / wmv / avi 老格式也能放；精简版 ExoPlayer + FFmpeg 解码，常见格式全覆盖。
- **失败自动换源**：地址失效时自动去别的片源找同名同集，从当前进度接着播。
- **预解析下一集**、跳片头片尾、倍速、弹幕、VR 视频。
- **去广告**：识别 HLS 里插播的广告切片（兼容 TVBox `rules`，另有通用规则），带安全阀，不会误删正片。
- **豆瓣热门 / 搜索联想**，只用来给搜索框出词。

### 下载
- MP4 断点续传，M3U8 多线程下载，完成后无损转封装为 MP4。
- 仅 Wi-Fi 下载：切到流量自动暂停，回到 Wi-Fi 自动继续。
- 可选"下载完自动移入私密空间"。

### 投屏
- DLNA 投屏。在线 m3u8 经手机中转：自动选最高画质、去广告、补请求头，电视端不用再折腾。

### 追更
- 收藏时记录集数，每 12 小时检查一次，有新集发通知；首页和电视首页都有「追更」栏。

### 本地视频
- 按文件夹浏览本机视频，预览 6 帧画面，连续播放。
- 单个 / 批量删除，单个 / 批量加密隐藏。

### 私密空间
- **真加密**：AES-256-CTR（没有 AES 指令的老 CPU 自动改用 ChaCha20），密钥分层（随机 DEK + PBKDF2 派生的 KEK），改密码秒级完成。
- **秒级搬入**：同一分区直接改名，原地先加密头尾和抽样块，播放器和相册都认不出；再由后台服务慢慢补全成整文件加密。几个 G 的视频也不用等。
- **断电安全**：每一步先写日志再改文件，崩溃或断电后下次解锁自动恢复。
- **还原**：原地解密，放回原来的文件夹，相册里重新出现。
- 指纹解锁、自动上锁宽限期、桌面图标伪装成「计算器」，通知里不出现敏感字样。
- 加密文件可直接播放，本地解密服务只监听 127.0.0.1，并带随机 token，上锁即失效。

### 备份与同步
- 导出 / 恢复片源、收藏、观看记录、进度、设置。
- WebDAV（坚果云、NAS）同步，手机和电视之间接着看。

### 电视
- 独立的电视首页，遥控器焦点适配，Leanback 启动器可见。

---

## 下载哪个版本

| 版本 | 内核 | 体积 | 适合 |
|---|---|---|---|
| `YingXia-x.y.z-arm64.apk` | Exo + VLC | 约 27MB | 绝大多数手机 |
| `YingXia-x.y.z-armv7.apk` | Exo + VLC | 约 24MB | 老手机、电视盒子 |
| `YingXia-x.y.z-lite-arm64.apk` | Exo + FFmpeg | 约 4.4MB | 不看 rmvb/wmv 的手机 |
| `YingXia-x.y.z-lite-armv7.apk` | Exo + FFmpeg | 约 4.4MB | 老设备、存储紧张 |

完整版和精简版包名、签名相同，可以互相覆盖安装，数据保留。

---

## 编译

### 用 GitHub Actions（推荐）
1. 把源码推到你自己的仓库。
2. 推送 `main`，或在 Actions 页面点 **Run workflow**，会跑单元测试并出 4 个 APK。
3. 想要正式签名，在 **Settings → Secrets and variables → Actions** 里添加：
   - `KEYSTORE_BASE64`：`base64 -w0 filmbox.jks` 的输出
   - `STORE_PASSWORD`、`KEY_PASSWORD`
   - `KEY_ALIAS`（可选，默认 `filmbox`）
4. 打 `v*` tag（如 `v4.2.0`）会自动发布 Release。

没配 Secrets 时会用调试签名出包（artifact `apk-debug-signed`），可以全新安装测试，但不能覆盖正式版。

### 本地编译
- JDK 17+、Android SDK platform 35 / build-tools 35、Gradle 8.9，或直接用 Android Studio 打开。
- 删掉 `gradle.properties` 里的 `android.aapt2FromMavenOverride`、`systemProp.javax.net.ssl.trustStore*`，以及两个 `build.gradle.kts` 里的 `buildDirectory` 行（作者编译机专用）。
- 在根目录建 `keystore.properties`（已在 .gitignore 里）：
  ```
  storeFile=filmbox.jks
  storePassword=...
  keyAlias=filmbox
  keyPassword=...
  ```
- 编译：
  ```bash
  gradle assembleRelease          # 全部 4 个包
  gradle assembleFullRelease      # 只要完整版
  gradle assembleLiteRelease      # 只要精简版
  gradle testFullDebugUnitTest    # 单元测试
  ```

> ⚠️ `filmbox.jks` 和 `keystore.properties` 千万别传到公开仓库。换签名后旧版无法覆盖安装，应用内更新也会拒绝。

---

## 目录结构

```
app/src/
├── main/java/com/ggaag/filmbox/
│   ├── data/      片源模型、CMS 接口、TVBox 解析、播放地址解析、健康分、追更、备份、豆瓣
│   ├── download/  MP4/HLS 下载、TS→MP4 转封装、前台服务
│   ├── player/    Exo/VLC 播放页、去广告、弹幕、VR 渲染、播放队列
│   ├── cast/      DLNA 投屏与局域网中转
│   ├── vault/     私密空间：SealV2 加密格式、密钥管理、后台补全、解密数据源
│   └── ui/        Compose 界面（手机 + 电视）
├── full/          VLC 内核实现
├── lite/          VLC 空实现（精简版）
└── test/          SealV2、HLS 去广告、TVBox 配置解析的单元测试
```

## 技术栈

Kotlin 2.0 · Jetpack Compose · Media3 ExoPlayer 1.5 · libVLC 3.6 · OkHttp 4 · Room · WorkManager · Coil

## 加密格式（FBV2）简述

文件长度不变，末尾追加 64 字节尾部：

```
0-3 "FBV2" | 4 state | 5 alg | 6 prof | 8-23 iv | 24-31 plainLen | 32-39 p | 40-47 done
```

- `alg`：0 = AES-256-CTR，1 = ChaCha20（RFC 8439）
- `prof`：快速档参数，0 = 头 8MB / 尾 8MB / 每 32MB 抽 1MB，1 = 头 4MB / 尾 4MB / 每 64MB 抽 1MB
- `state`：1 快速加密中 / 2 已封存（`done` 推进到末尾即整文件加密）/ 3 还原中
- 按绝对偏移取密钥流，可以任意位置解密，播放拖动不受影响。旧版 FBV1 文件照常读取。

更新日志见 [BUILD.md](BUILD.md)。

---

## 反馈

遇到问题请提 Issue，最好附上「设置 → 崩溃日志」里分享出来的那一份（只存在本地，不会自动上传）。

## 免责声明

本项目仅供学习交流。影匣不提供、不存储、不分发任何影视资源，片源均由使用者自行添加，由此产生的一切后果与作者无关。
