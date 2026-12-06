import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * Aerial Play：一个只做「搜索 → 播放」的电视播放器，自己的包名，不需要 TVBox。
 *
 * 取流与探测代码在 `content` library 里（`implementation(project(":content"))`），和 Aerial 共用一份：
 * 找片、判速、本地 HLS 转发、多上游仲裁、滑窗缓存。桌面、壁纸、守卫、TVBox 交互一个都不带。
 *
 * 轻在两点：不带 spider/jar 引擎（只做直连 JSON 采集站），以及不带 Compose（纯 View）。
 */
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.orchard.tv.player"
    compileSdk = 36
    // 这台机器只装了 build-tools 36.1.0，AGP 默认要 35.0.0。
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "app.orchard.tv.player"
        // 和 Aerial 一样支持到 Android 5.0。
        minSdk = 21
        targetSdk = 34
        // 1.8：修长按 OK 反复播放/暂停、长按频道键连跳集；首页 singleTask；
        // 只有解析地址的源不再渲染一片点不动的格子。
        // 1.93：手机扫码弹窗宽度、九宫格词频直选、设置面板（自动切线/清缓存）、
        // 精选空态引导、频道空态布局、按钮选中/焦点双态、详情页精简状态行、
        // 选集面板自动定位当前集。
        versionCode = 24
        versionName = "1.95"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":content"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // 1.8 是最后一个还支持 Android 5.0 的 Media3（1.9 把 minSdk 提到 23）。
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.1")
    implementation("androidx.media3:media3-ui:1.8.1")
    testImplementation("junit:junit:4.13.2")
}
