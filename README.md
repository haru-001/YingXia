# 影匣 FilmBox

作者：**haru**

一个给自己用的 Android 影视播放器：聚合搜索、在线播放、下载、投屏，再加一个真正能放心用的私密空间。
手机、平板、电视盒子都能用，最低支持 Android 5.0。

> 影匣本身不提供任何影视内容，也不内置片源。所有片源都由使用者自己添加，请只添加你有权访问的内容，并遵守当地法律法规。

---

## 为什么写它

市面上的壳子要么广告多，要么私密功能只是"藏个文件夹"，要么老电视盒子跑不动。
影匣想做到三件事：**打开就能看、广告尽量少、藏起来的视频别人打不开**。

## 功能

### 找片与播放
- **聚合搜索**：多个片源并发搜索（12 路，单站 10 秒超时），同名同年份的结果合并成一张卡，默认进最稳的那个源。
- **片源健康分**：按成功率和耗时打分并持久化，片源管理页红黄绿一眼看清。
- **TVBox / 影视仓配置直接导入**：支持带注释 JSON、Base64 伪装、多仓 `urls`；type 0/1/4 站点、JSON 解析和网页解析、`flags` 线路规则。（type 3 爬虫暂不支持）
- **双内核**：ExoPlayer + VLC，Exo 解不了的自动切 VLC，rmvb / wmv / avi 老格式也能放。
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
- **秒加密**：只改名、不复制——搬进同一存储卷的隐藏库目录（SD 卡也支持），只把头 4MB、尾 4MB 和每 64MB 中的 1MB 原地加密。几个 G 的视频也是一瞬间，其他播放器和相册都读不出来。Android 11+ 需要开启「所有文件访问」。
- **还原**：原地解密，放回原来的文件夹，相册里重新出现。
- 密码只用来解开随机生成的主密钥，所以改密码是秒级的。支持指纹解锁、自动上锁宽限期，桌面图标可以伪装成「计算器」，通知里不出现敏感字样。
- 加密文件可直接播放。本地解密服务只监听 127.0.0.1，地址带随机 token，上锁后立即失效。
- 不做断电保护：加密或还原的那一瞬间断电，那个文件可能损坏。

### 外观
- 七套深色主题：落日橙、樱花粉、深海蓝、薄荷绿、暮光紫、香槟金、纯黑 OLED。在设置 → 界面里点一下，立即生效。

### 备份与同步
- 导出 / 恢复片源、收藏、观看记录、进度、设置。
- WebDAV（坚果云、NAS）同步，手机和电视之间接着看。

### 电视
- 独立的电视首页，遥控器焦点适配，Leanback 启动器可见。

---

## 下载哪个包

| 文件 | 适合 |
|---|---|
| `YingXia_v4.2.x_Phone.apk` | 安卓手机、平板（64 位） |
| `YingXia_v4.2.x_TV.apk` | 电视盒子、智能电视（默认大屏界面） |

两个包可以互相覆盖安装，数据会保留。

## 在线升级

App 默认会去编译它的那个 GitHub 仓库的 Releases 查更新，用 GitHub Actions 编译时会自动写进去。打一个 `v` 开头的 tag（比如 `v4.3.0`）发布后，用户在 App 里就能检查到并直接升级。

- 设置 → 检查更新 → 更新地址：可以改成别的仓库（`https://github.com/用户/仓库` 或 `用户/仓库`），也可以填自建的 `version.json`。
- 国内下载 GitHub 慢时，可以填「下载加速前缀」，例如 `https://ghfast.top/`。
- 新版本必须用同一个 `filmbox.jks` 签名才能覆盖安装，否则 App 会拦下这个包。

---

## 编译

### 用 GitHub Actions（推荐）
1. 把源码推到你自己的仓库。
2. 推送 `main`，或在 Actions 页面点 **Run workflow**，会跑单元测试，出手机版和电视盒子版两个 APK，并自动发布 Release。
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
  gradle assembleRelease                        # 手机版 + 电视盒子版
  gradle assembleRelease -PupdateRepo=用户/仓库   # 本地编译时指定在线升级查哪个仓库
  gradle testPhoneReleaseUnitTest               # 单元测试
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
└── test/          SealV2、HLS 去广告、TVBox 配置解析的单元测试
```

## 技术栈

Kotlin 2.0 · Jetpack Compose · Media3 ExoPlayer 1.5 · libVLC 3.6 · OkHttp 4 · Room · WorkManager · Coil

## 加密格式（FBV2）简述

文件长度不变，末尾追加 64 字节尾部：

```
0-3 "FBV2" | 4 state | 5 alg | 6 prof | 8-23 iv | 24-31 plainLen | 32-39 p | 40-47 done
```

- 只有头 4MB、尾 4MB、每 64MB 的第 1 个 1MB 被异或加密（`prof` = 2），其余是原始数据
- `alg`：0 = AES-256-CTR（新文件）；1 = ChaCha20，只有旧版写过，照常能读
- `prof` 0/1、`done` > 0 是 4.1 及以前的旧格式，照常能读、能还原
- `state`：1 加密中 / 2 已加密 / 3 还原中
- 按绝对偏移取密钥流，可以任意位置解密，播放拖动不受影响。旧版 FBV1 文件照常读取。

更新日志见 [BUILD.md](BUILD.md)。

---

## 反馈

遇到问题请提 Issue，最好附上「设置 → 崩溃日志」里分享出来的那一份（只存在本地，不会自动上传）。

## 免责声明

本项目仅供学习交流。影匣不提供、不存储、不分发任何影视资源，片源均由使用者自行添加，由此产生的一切后果与作者无关。
