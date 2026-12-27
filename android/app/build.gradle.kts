plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Carry the same reviewed notices in both APKs. Only these named files may become assets.
val sourceRoot = rootDir.parentFile
val androidInventory = sourceRoot.resolve("licenses/android.tsv")
val ferryNotices = tasks.register<Sync>("ferryNotices") {
    into(layout.buildDirectory.dir("generated/ferryNotices"))
    val texts = listOf("LICENSE", "NOTICE", "BRANDING.md", "THIRD_PARTY_NOTICES.md", "licenses/android.tsv")
        .map { sourceRoot.resolve(it) }
    from(texts) { into("ferry-licenses") }
    doFirst { check(texts.all { it.isFile }) { "Missing Ferry license text. Build from the full source archive." } }
}

val verifyReleaseNotices = tasks.register("verifyReleaseNotices") {
    val dependencies = providers.provider {
        configurations.getByName("releaseRuntimeClasspath").incoming.artifacts.artifacts.mapNotNull {
            val id = it.id.componentIdentifier as? org.gradle.api.artifacts.component.ModuleComponentIdentifier
            id?.let { component -> "${component.group}:${component.module}:${component.version}" }
        }.toSortedSet()
    }
    inputs.file(androidInventory)
    inputs.property("releaseArtifacts", dependencies)
    doLast {
        val expected = androidInventory.readLines().drop(1).filter { it.isNotBlank() }.map {
            val fields = it.split('\t')
            check(fields[2] == "Apache-2.0") { "Review new Android license for ${fields[0]}" }
            "${fields[0]}:${fields[1]}"
        }.toSortedSet()
        val actual = dependencies.get()
        check(expected == actual) {
            "Review licenses/android.tsv. Added ${actual - expected}, removed ${expected - actual}"
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(ferryNotices) }
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseNotices) }

android {
    sourceSets.getByName("main").assets.srcDir(ferryNotices)
    namespace = "com.lsdlite"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lsdlite"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "0.5.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // Keep com.lsdlite available for the old debug-signed installation during migration.
            applicationIdSuffix = ".ferry"
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        // 截图测试（UiSnapshotTest）要用到 Compose / Material 的资源。
        unitTests.isIncludeAndroidResources = true
        // Robolectric 注册的 Conscrypt 读取 TLS 对端地址时需要访问 JDK 17 的 InetAddress。
        // 仅限本地测试 JVM，打包和手机端不使用这个参数。
        unitTests.all { it.jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED") }
    }

    // 升级旧工作区时 assets 内可能仍留有旧证书。所有构建类型均排除密钥文件。
    androidResources {
        ignoreAssetsPatterns += listOf("*.p12", "*.pfx", "*.jks", "*.keystore", "*.key", "*.pem", "*.dpapi")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    // Ferry patch (v0.6): 正规矢量图标。核心包只带十几个基础图标，
    // Refresh / Settings / Bluetooth / Send / Folder 都在 extended 里。
    // 版本由上面的 compose-bom 管理，不单独钉版本。
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // 纯逻辑单测：不碰 Android 框架，能在 JVM 上直接跑（ReceiveServer.sanitize
    // 里的文件名清洗、Saver 的重名处理、MimeTypes 的扩展名推断都属于这类）。
    testImplementation("junit:junit:4.13.2")
    // 界面截图自检：Robolectric 原生图形模式把 Compose 画到 Bitmap，
    // 没有真机/模拟器时也能看到实际渲染效果。只在 test 里用，不进 APK。
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.6.1")
}
