import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * 取流与探测的共用层：Aerial 和 Aerial Play 都依赖它，代码只有一份。
 *
 * 里面是「和界面无关」的那部分——找片、测速、判会不会卡、本地 HLS 转发、多上游仲裁。
 * 包名仍然是 `app.orchard.tv.system`，所以从 app 模块搬过来时上层一行都没改。
 */
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.orchard.tv.content"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // ShowProbe / StreamVerdict 都是并发探站的。
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
}
