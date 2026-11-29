# 影匣 (FilmBox) 编译说明

- 环境：JDK 17+、Android SDK platform 35 / build-tools 35、Gradle 8.9（或 Android Studio Koala+ 直接打开本目录）。
- `gradle.properties` 里的 `android.aapt2FromMavenOverride`、`systemProp.javax.net.ssl.trustStore*` 是我这边 ARM 编译机专用的，本地编译前删掉。
- `build.gradle.kts` / `app/build.gradle.kts` 里 buildDir 指到了 `/tmp/fbbuild3`，本地可删掉那两行。
- `local.properties` 改成你自己的 `sdk.dir`。
- 签名：密码不再写在 gradle 里，改从根目录 `keystore.properties` 读取（已加入 .gitignore，别传到公开仓库）。
  继续用同一个 `filmbox.jks` 才能覆盖安装旧版。
- 编译：`gradle assembleRelease`

## 目录
- data/  片源模型、存储、CMS 接口（含磁盘缓存、聚合分组）、播放地址解析（含预解析缓存）、片源健康分、追更、备份
- download/  MP4 断点 + HLS 多线程下载、合并、TS→MP4 转封装、仅 Wi-Fi、前台服务
- vault/  私密空间：FBV2 原地加密、DEK/KEK 密钥分层、后台补全服务、Exo 解密数据源、VLC 本地解密服务
- player/  Exo/VLC 双内核、VR 渲染、播放页（失败自动换源、预解析下一集）
- ui/  各页面 Compose 界面

## 3.0 更新内容
### 私密空间
- 新加密格式 FBV2：库目录在 `/sdcard/.FilmBoxVault/`（带 .nomedia）。开了「所有文件访问」时，同一分区直接改名搬入，原地加密：
  先只加密头 8MB、尾 8MB 和每 32MB 抽 1MB（约 3%~4% 数据，几 GB 的视频也是秒级），再由前台服务在后台补全成整文件加密。
- 断电/崩溃安全：每段先写日志再改原文件；下次解锁自动恢复搬到一半、加密到一半、还原到一半的文件。
- 还原同样是原地解密 + 改名回原文件夹，不复制、不占双倍空间。
- 跨分区（SD 卡、下载目录在 Android/data 下）或没有所有文件权限时，自动回退成复制 + 整文件加密（同样写成 FBV2）。
- 密钥分层：随机 DEK 加密文件，密码只包装 DEK。改密码秒级完成，指纹解锁不用重开。旧库第一次解锁自动迁移，旧文件不用重加密，FBV1 文件照常播放/还原。
- 自动上锁支持宽限期（立即 / 30 秒 / 1 分钟 / 5 分钟）；选文件期间不锁，但最多放宽 10 分钟。
- 播放读取不再每次分配新数组，减少卡顿；播放和后台补全同一个文件时按块互斥。
### 搜索与片源
- 搜索结果按「片名（+ 年份）」合并成一张卡，显示「N 个源」，默认进健康分最高的源，可展开其它源。
- 片源健康分（成功率 + 耗时，持久化）：搜索按健康分排序；片源管理页红黄绿点，连续失败标「最近总失败」。
- 聚合搜索并发 6 → 12，单站超时 15s → 10s。
- 首页分类和第一页磁盘缓存：冷启动先显示上次的数据，再后台刷新。
### 播放
- 播放失败（地址失效 + 片源刷新也不行）时自动去其它片源找同名同集，从当前进度接着播；错误面板多了「换源」按钮。
- 播放当前集 8 秒后预解析下一集地址，连播更快。
### 追更
- 收藏时记录集数，每 12 小时联网检查一次，有新集发通知；首页「追更」栏、收藏页「更新」角标；设置里可「现在检查一次」。
### 下载
- M3U8 下载完成后转封装成 MP4（不重编码，失败保留 TS）。
- 仅 Wi-Fi 下载：切到流量自动暂停，回到 Wi-Fi 自动继续。
### 备份与同步
- 导出/恢复：片源、收藏、观看记录、播放进度、看过的集、跳片头片尾、设置（不含私密空间和 WebDAV 密码）。
- WebDAV（坚果云、NAS）上传/恢复，手机和电视之间同步进度。
### 其它
- 观看记录合并写盘（2 秒一次），退到后台立即落盘。
- 检查更新和下载安装包改用正常校验证书的连接，并校验安装包签名与当前版本一致。

## 3.1.0 更新（versionCode 14）
- 按 CPU 分包：arm64-v8a（绝大多数手机，约 27MB）和 armeabi-v7a（老手机、电视盒子，约 24MB），原来通用包约 48MB。
- 伪装密码：在解锁界面输入它会进入一个独立的伪装空间（filesDir/vault/decoy + /sdcard/.FilmBoxVault/.d），主空间内容不可见；指纹始终进入主空间。
- 桌面图标伪装：activity-alias LauncherDefault / LauncherDisguise（「计算器」）二选一启用。注意：从 3.0 升级后桌面上的旧快捷方式可能失效，需要从应用列表重新拖出。
- 后台补全任务各自携带文件、密钥副本和所属空间，不再共用一把全局密钥；重新打开「后台补全」会立即继续。
- PlayerActivity 拆分：各面板和小组件移到 PlayerPanels.kt（1575 → 1158 行）。
- 删除无用代码：continueDl、deleteLauncher、findHistory、isFav、SourceHealth.stat、lineNames、FollowWorker.runNow、switchEngine、Badge、CtrInput、pendingFull，以及 proguard 里对 vault 包的整包 keep。
- 更新检查支持 version.json 的 apk_arm64 / apk_armv7，GitHub Release 会按文件名选对应架构。

## 3.2.0（versionCode 15）
- 去掉伪装密码（用户不需要）；桌面图标伪装保留。
- ChaCha20：SealV2 尾部第 5 字节 alg（0=AES-CTR，1=ChaCha20/RFC 8439，纯 Kotlin，不依赖 API 28）。启动时读 /proc/cpuinfo，CPU 没有 aes 指令才对新文件用 ChaCha20；旧文件 alg=0 照常读写。JVM 测试：RFC 8439 2.4.2 向量 + 任意偏移 + 两种算法各跑完整封存/补全/断电恢复/还原/复制套件，167 项通过。
- Room 2.6.1（KSP 2.0.20-1.0.25）：观看记录、收藏存 filmbox.db；首次启动把 SharedPreferences 里的 history/favs JSON 搬进库并删键。备份仍导出成旧键名，新旧版本可互相导入（导入后 reload 会再次触发搬迁）。
- 电视首页加「追更」行（收藏里有更新的）。
- 设置「下载完自动移入私密空间」：下载完成或私密空间解锁时自动加密移入；上锁期间显示「解锁私密空间后自动移入」。
- 设置「严格校验 HTTPS 证书」（默认关）：片源/播放/下载/封面跟随它；更新、安装包、WebDAV、豆瓣始终严格。封面客户端重启后生效。
- 体积：arm64 27,132,420 字节、armv7 24,284,143 字节（比 3.1 各多约 3.5KB）。

## 4.2.0（versionCode 18）

### 只保留一个版本
- 去掉 lite 精简版和 full/lite 分包配置，VLC 内核代码移到 `app/src/main`。每次编译出 arm64、armv7 两个包。
- 单元测试命令改为 `gradle testDebugUnitTest`。

### GitHub 编译与在线升级
- 推送 main、打 `v*` tag，或在 Actions 页面手动 Run workflow，都会跑测试并出包。
- 配了 Secrets（`KEYSTORE_BASE64`、`STORE_PASSWORD`、`KEY_PASSWORD`、`KEY_ALIAS`）就用正式签名；没配就用调试签名，artifact 名为 `apk-debug-signed`。
- 推送 main/master 或手动 Run workflow 时，按 versionName 自动建 `v<版本>` tag 并发布或更新 Release（同版本重复推送会覆盖 APK）；自己推 `v*` tag 也会发布。必须配了签名 Secrets 才会发布，没配时日志里有警告。
- 在线升级：Actions 编译时会把当前仓库写进 `BuildConfig.UPDATE_REPO`，App 默认就去这个仓库的 Releases 检查更新。
  - 先查 api.github.com，能拿到更新说明。
  - 被限流或连不上时，改从 github.com/…/releases/latest 的跳转取 tag，再按 `YingXia-版本-arm64/armv7.apk` 拼出下载地址。
  - 设置 → 检查更新 → 更新地址，可以改填其它仓库（`https://github.com/用户/仓库` 或 `用户/仓库`）或自建的 version.json。
  - 也可以填「下载加速前缀」（如 `https://ghfast.top/`），国内直连 GitHub 慢时用。
  - 「忽略此版本」改为按版本名记录。修正了 armv7 设备可能选到 arm64 包的问题。
  - 签名必须一致才能覆盖安装，所以要一直用同一个 filmbox.jks。

### 私密空间：轻加密
- 目标只是让其他播放器、相册读不出来：加密头 4MB、尾 4MB、每 64MB 的第 1 个 1MB（尾部 prof=2）。几 GB 的视频也是一瞬间完成。
- 不再在后台补全整文件加密：删掉了 VaultSealer、对应的前台服务、设置开关和「快速加密」角标。
- 不再做断电保护：去掉了 .jr 日志和 fsync。加密或还原过程中断电，那个文件可能损坏。
- 新文件统一用 AES-CTR。旧文件（prof 0/1、ChaCha20、补全过一部分的）照常能播放、能还原。
- 跨分区或没有「所有文件访问」权限时，先原样复制进库，再同样只加密这几块。
- 封面：Android 8.1+ 直接解码 480 宽的小图。批量导入时，同分区的同时处理 4 个。

### 加密不用先打开私密空间
- 主密钥（DEK）在 App 私有目录 `files/vault/dek.bin` 也存了一份。本地视频、下载里点「加密隐藏」，或下载完自动移入，都直接加密，不弹密码框。
- 密码只管「看」：浏览私密空间列表、播放、还原时才要求解锁。上锁后列表仍留在内存里，所以上锁状态下也能继续加密新视频；界面只在解锁后才显示列表。
- 从没设过密码时也能加密，会自动生成密钥。之后第一次设置密码会沿用这把密钥，之前加密的视频照常能看。
- 旧版升级的用户需要先打开一次私密空间（输一次密码），密钥会自动存下，之后就不用再解锁了。

### 功能按键整理（去重、去多余）
- 「我的」页：去掉与顶部数字栏重复的「片源管理」「观看记录」「我的收藏」三行，只留「源库」「设置」「私密空间」。
- 设置页：解析接口、去广告规则、严格 HTTPS 原来混在「下载」里，挪到新的「片源与网络」分组；「崩溃日志」和「清空崩溃日志」合成一行（右侧「清空」）。
- 播放页：去掉底栏的播放/暂停（屏幕中间已有）和底栏的「投屏」（顶栏已有）；弹幕的「弹」开关和「弹幕设置」合成一个按钮，亮着表示开启，点开面板里开关、设置都在。

### 手机版 / 电视盒子版
- 不再按 CPU 分包，改为两个 flavor：
  - `phone`：arm64-v8a，界面自动识别，文件名 `YingXia_v4.2.37_Phone.apk`。
  - `tv`：armeabi-v7a，32 位和 64 位盒子都能装，默认大屏界面，文件名 `YingXia_v4.2.37_TV.apk`。
- 两个包的包名、签名相同，可以互相覆盖安装。在线升级时，手机版只选 Phone 包，电视版只选 TV 包。
- 文件名不用中文，因为 GitHub Release 会把中文文件名改掉。
- 本地编译：`gradle assemblePhoneRelease` / `assembleTvRelease`，或者 `assembleRelease` 两个一起编。

### 图标
- 重新设计了图标：深紫到黑的渐变底，橙红渐变的「匚」形框，中间是播放键。新增 TV 横幅「影匣 · YingXia · by haru」。
- 自适应图标改用 PNG 图层，不再用带渐变的矢量图。以前部分文件管理器、安装器解析 APK 时，渲染不了矢量渐变，显示为空白图标；现在 mdpi 到 xxxhdpi 每档都有方形和圆形 PNG。

### 主题
- 设置 → 界面 → 主题，共 7 套：落日橙、樱花粉、深海蓝、薄荷绿、暮光紫、香槟金、纯黑 OLED。点一下立即生效，不用重启。
- 实现方式：`C.*` 全部改成读 Compose 状态的 getter，切换时所有界面自动重组；导航栏和窗口底色同步跟着变。
- 只提供深色主题：播放页、海报遮罩上大量白字，用浅色底会看不清。

### 作者
- 作者 haru：写进 `BuildConfig.AUTHOR`，「我的」页底部显示「版本 x · by haru」。

### 编译提速
- 单元测试和打包合成一次 gradle 调用，只启动、配置一次。
- 单元测试改跑 release 变体（`testPhoneReleaseUnitTest`），和打包共用同一份 Kotlin 编译结果，不再 debug、release 各编译一遍。
- 开启 `org.gradle.caching`、`org.gradle.parallel`；setup-gradle 会缓存依赖和构建缓存，第二次起明显更快。

### 版本号自动递增
- GitHub Actions 编译时版本号自动加上构建序号：versionName `4.2.0` → `4.2.<第几次构建>`，versionCode `18` → `18*10000+构建序号`。每次编译都是新版本，Release tag 为 `v4.2.<序号>`，App 在线升级能检查到。
- 本地编译仍是 `4.2.0` / `18`。要升大版本，改 `app/build.gradle.kts` 里的 `baseCode` / `baseName`。

### 弹幕修复
- 时间校准方向反了：设「延后 1 秒」，弹幕实际提前了 1 秒。已改正。
- 弹幕服务第一次请求某一集时，常常现去源站抓取，先返回 0 条（实测庆余年第二季第 3 集：第一次 0 条，第二次 37561 条）。现在拿到空结果会隔 1.5 秒再要，最多 3 次。
- 手动绑定记录绑在哪个弹幕源上，加载时先去那个源。以前在备用源上绑定的剧，会被主源的自动匹配抢先，等于没生效。

### 秒加密 / 秒还原：只改名，不复制
- 导入时，先把视频改名搬进**同一存储卷**的 `.FilmBoxVault`（内置存储、SD 卡各有一个）。改名失败的话（比如下载目录和库目录不在同一个挂载点），就在原文件夹里改名成隐藏文件 `.<id>.vbx`。然后只原地加密那十几个 1MB 块。全程不复制，几 GB 也是一瞬间。
- 封面和时长改成导入完成后，在后台从加密文件里边读边解密获取（Android 6+），导入本身不用等。
- 条目里记录加密文件路径 `p` 和原文件夹的绝对路径 `od`。还原时原地解密，再改名回原文件夹，SD 卡上的视频也能直接回到 SD 卡。
- 应用自己的下载目录不需要任何权限，也走这条秒加密通道。
- Android 11+ 没开「所有文件访问」时，点加密会先弹窗：选「去开启」，回来后自动继续；选「这次先复制」就是以前的慢速复制模式。
- 只有之前用复制模式导入、存在 App 私有目录里的旧文件，还原时还要复制一遍。

### 加密视频播放提速
- `SealV2.Reader` 按 1MB 整块读取，只解密被加密的那几块，并缓存最近 4 块。播放器探测格式时反复读文件头、MP4 跳到文件尾读索引，都直接命中缓存。顺序播放时每 1MB 才读一次磁盘，以前是每次小读取都要 seek + read。VLC 走的本地 HTTP 服务也一样受益。
- 本地 / 加密视频拖动进度时直接跳到最近的关键帧（`SeekParameters.CLOSEST_SYNC`），4K、长 GOP 的片子拖动快很多。在线视频不变。
- 说明：现在只有约 3% 的数据需要解密，加密本身对播放速度几乎没有影响。

### 本地视频：删除和批量删除
- 单个：视频右上角 ⋮ → 删除。
- 批量：进入多选 → 勾选 → 点顶栏垃圾桶。
- Android 11+ 由系统弹一次确认框，整批删除。删除后无法恢复。

### 弹幕
- 实测两个默认弹幕服务都能用：搜剧、取集列表、拉弹幕都正常。
- 修正：服务端自动匹配兜底时，剧名或季数对不上就不采用。以前「庆余年第二季」会被配成第一季的弹幕，「进击的巨人 第四季」会被配成同名真人电影。

### 测试
- SealV2Test 重写：覆盖 ChaCha20 测试向量；新文件的加密、读取和还原（0 字节到 70MB）；旧格式文件的读取和还原（2 种算法 × 2 种档位 × 3 种补全进度）。
- 测试改成边读边比较，不再整份读进内存。Gradle 测试堆设为 2g，修掉 GitHub 上的 OutOfMemoryError。在 300MB 堆下也已跑通。

## 4.1.0（versionCode 17）

### TVBox 源适配
- 源库订阅地址可直接填 TVBox / 影视仓配置（支持带注释 JSON、`**`+Base64 伪装、整段 Base64、多仓 `urls`，最多合并 8 仓）。
- sites：type 0（XML）、1（JSON）、4（远程接口）导入为片源；站点 `playUrl` → 片源解析、`header` → 请求头。type 3 爬虫（jar/js）不支持，导入时提示跳过数量。
- parses：type 1 JSON 解析、type 0 网页解析（隐藏 WebView 嗅探）；`ext.flag` 限定线路；`flags` 决定哪些线路走解析。
- 线路级解析（`PlayResolver.resolve(..., flag)`）：线路标识命中 flags 或地址是官方平台网页时，JSON 解析并发取最快（最多 4 个、10 秒），失败再走网页解析。
- 播放器「更多」里可给当前线路单独选解析接口，按线路标识记住（`Store.parseFor`）。
- 设置里可看/清空解析接口和导入的去广告规则。

### 去广告（`player/HlsAdFilter.kt` 重写、`player/AdRules.kt`）
- 兼容 TVBox `rules`（hosts + regex，含 #EXT 正则与时长数字），内置暴风/量子/非凡/索尼/海外看/星星规则，导入配置时合并。
- 通用识别：切片目录/域名少数派、CUE-OUT/SCTE-35、广告关键字、DISCONTINUITY 短组（异域名/特征）、小数位精度不同的短组。
- 安全阀：单次命中 >20 片不删；总删除 >35% 或结果无效则原样返回。
- 播放、下载、投屏中转共用；播放时提示「已去除 N 段广告切片」。

### 投屏
- 在线 m3u8 改为经手机中转（`LanServer.hlsUrl`）：主列表选最高分辨率/码率子列表、去广告、地址绝对化。
- 需要请求头的线路自动转发切片；投屏面板可开「视频数据也经手机转发」。需请求头的 mp4 直链整条转发（`proxyUrl`）。

### 画质与流畅
- Exo：默认锁最高码率（播放器「更多」可改自适应）、起播带宽估计 8 Mbps、异步 MediaCodec 队列。
- 首页/TV 首页横向列表补 key。

### 测试
- `src/test`：HlsAdFilterTest（8）、TvBoxTest（2）、SealV2Test，`testFullDebugUnitTest` 通过。仍未真机测试。

## 4.0.0（versionCode 16）

### 两个版本
- `full`（完整版）：Exo + VLC，和以前一样，rmvb/wmv/avi 等老格式都能放。约 24–27MB。
- `lite`（精简版）：只有 Exo + FFmpeg 解码，不带 libvlc，约 4.4MB。m3u8/mp4/mkv/flv、HEVC、AC3/DTS 等常见格式都能放；rmvb、wmv、部分 avi 放不了。设置和播放器里不再显示 VLC 选项。versionName 带 `-lite`。
- 两个版本包名、签名相同，可以互相覆盖安装，数据保留。
- 编译：`gradle assembleFullRelease` / `assembleLiteRelease`；VLC 代码在 `app/src/full`，精简版的空实现在 `app/src/lite`。
- 应用内更新：精简版读 version.json 的 `apk_lite_arm64` / `apk_lite_armv7`；GitHub Release 里精简版只选文件名带 `lite` 的包，完整版只选不带 `lite` 的。

### 流畅度
- 海报改用 AsyncImage（以前每张图都是一次 SubcomposeAsyncImage 子组合，滑列表最费），占位图画在底下，图片淡入。
- 低内存设备（isLowRamDevice，多是老电视盒）图片用 RGB565，内存减半。
- 加了 profileinstaller：Compose 等库自带的基线配置在安装后会被预编译，冷启动和首次滑动更顺。
- 首页网格加 contentType，复用更好。

### 美化
- 首页、电视首页、详情页加载时显示骨架屏（流光动画），不再是转圈。
- 页面切换动画：二级页从右侧轻推入，返回反向；标签页之间淡入淡出；电视端只淡入淡出。
- 底部导航：选中项有胶囊底色、弹簧动画和颜色过渡，顶部细分隔线。
- 海报卡片：触屏按下轻微缩小回弹；遥控器聚焦时加阴影。

### 稳定性与工程
- 本地崩溃日志：`files/crash`，最多 10 份。「设置」里出现「崩溃日志」可分享最近一份、可清空。不上传。
- AES-CTR 与搬运逻辑抽到 `vault/Crypto.kt`（纯 JVM），SealV2 不再依赖 Vault 对象。
- 单元测试进工程：`app/src/test/.../SealV2Test.kt`（ChaCha20 RFC 8439 测试向量、任意偏移、两种算法的封存/补全/断电恢复/还原/复制）。`gradle testFullDebugUnitTest`。
- 批量导入/还原的进度计数改为 AtomicLongArray。
- GitHub Actions：`.github/workflows/build.yml`。推送 main 跑单元测试；在 Secrets 里放好 `KEYSTORE_BASE64`、`STORE_PASSWORD`、`KEY_PASSWORD`（`KEY_ALIAS` 可选）后自动出 4 个 APK；打 `v*` tag 自动发 Release。工作流会自己删掉本文件下面说的沙箱专用配置。
- 源码包不再带 `keystore.properties` 和 `filmbox.jks`（.gitignore 也已排除），签名文件单独交付，请自己妥善保存。
- 已核实：VaultHttpServer 只监听 127.0.0.1，路径里带随机 token，密钥取自已解锁的 Vault，锁上后直接 403。
- 修了版本号比较：`4.0.1-lite` 这类带后缀的版本以前会被读成 4.0.0。
