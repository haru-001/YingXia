import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.ggaag.filmbox"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    lint { checkReleaseBuilds = false; abortOnError = false }
    defaultConfig {
        applicationId = "com.ggaag.filmbox"
        minSdk = 23  // 5.0.0 起不再支持安卓 5（Media3 1.9 要求安卓 6）
        targetSdk = 34
        // 版本号：本地编译就是下面两个值；GitHub Actions 编译时自动带上构建序号，每次编译都不一样、只增不减：
        //   versionName 5.6.0 → 5.6.<第几次构建>，versionCode 29 → 29 * 10000 + 构建序号
        // 每次发新功能版本就改这里（4.2.0/18 → 4.3.0/19 → …），之后 CI 的编译号自动接着往上走。
        val baseCode = 31
        val baseName = "5.8.0"
        val run = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        versionCode = if (run != null) baseCode * 10000 + run else baseCode
        versionName = if (run != null) baseName.substringBeforeLast('.') + "." + run else baseName
        vectorDrawables { useSupportLibrary = true }
        // 应用内更新默认查的 GitHub 仓库（用户/仓库）。GitHub Actions 里自动取当前仓库，本地编译可用 -PupdateRepo=用户/仓库 指定
        val repo = (project.findProperty("updateRepo") as String?) ?: System.getenv("GITHUB_REPOSITORY") ?: ""
        buildConfigField("String", "UPDATE_REPO", "\"$repo\"")
        buildConfigField("String", "AUTHOR", "\"haru\"")
    }
    // 两个包：手机版（arm64，绝大多数手机）和电视盒子版（armv7，32/64 位盒子都能装，默认大屏界面）。包名、签名相同
    flavorDimensions += "device"
    productFlavors {
        create("phone") {
            dimension = "device"; isDefault = true
            ndk { abiFilters += "arm64-v8a" }
            buildConfigField("boolean", "TV", "false")
        }
        create("tv") {
            dimension = "device"
            ndk { abiFilters += "armeabi-v7a" }
            buildConfigField("boolean", "TV", "true")
        }
    }
    // 安装包文件名：YingXia_v5.6.37_Phone.apk / YingXia_v5.6.37_TV.apk（GitHub Release 不认中文文件名，所以用英文）
    applicationVariants.all {
        val v = this
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "YingXia_v${v.versionName}_${if (v.flavorName == "tv") "TV" else "Phone"}${if (v.buildType.name == "debug") "_debug" else ""}.apk"
        }
    }
    // 没有 keystore.properties（比如 GitHub 上没配 Secrets）时用调试签名出包，至少能装上测试；
    // 注意调试签名的包不能覆盖安装正式版，应用内更新也会因签名不一致拒绝
    val hasKs = rootProject.file("keystore.properties").exists() || System.getenv("FILMBOX_STORE_PASS") != null
    signingConfigs {
        // 签名信息放在不进仓库的 keystore.properties 里（storeFile / storePassword / keyAlias / keyPassword）
        create("rel") {
            val p = Properties()
            rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { p.load(it) }
            storeFile = file("../" + p.getProperty("storeFile", "filmbox.jks"))
            storePassword = p.getProperty("storePassword", System.getenv("FILMBOX_STORE_PASS") ?: "")
            keyAlias = p.getProperty("keyAlias", "filmbox")
            keyPassword = p.getProperty("keyPassword", System.getenv("FILMBOX_KEY_PASS") ?: "")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (hasKs) "rel" else "debug")
        }
        debug { signingConfig = signingConfigs.getByName(if (hasKs) "rel" else "debug") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true; unitTests.all { it.maxHeapSize = "2g" } }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.02")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-process:2.8.6")
    val media3 = "1.9.3"  // 5.0.0 起 minSdk 23；1.10 起要 compileSdk 36，暂停在 1.9.x
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("androidx.media3:media3-database:$media3")  // 播放缓存 SimpleCache 的索引库（4.6.0）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.palette:palette-ktx:1.0.0")       // 详情页按海报取色（5.0.0）
    implementation("com.google.zxing:core:3.5.3")               // 电视端扫码遥控的二维码（5.0.0）
    implementation("com.google.android.gms:play-services-cast-framework:21.5.0")  // 5.8.0 Chromecast 投屏（没有谷歌服务的手机自动不显示）
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation("org.videolan.android:libvlc-all:3.7.2")  // 3.7.3 起要求 compileSdk 37，3.7.4+ 要 36
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // WorkManager 本身就带 Room，这里只是升到同一个版本并生成代码，几乎不增加体积
    implementation("androidx.room:room-runtime:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
