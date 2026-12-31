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
    val texts = listOf(
        "LICENSE", "NOTICE", "BRANDING.md", "THIRD_PARTY_NOTICES.md", "licenses/android.tsv",
        "licenses/rust-android.tsv", "licenses/android/COMPONENTS.tsv", "licenses/android/LICENSE-TEXTS.txt",
    ).map { sourceRoot.resolve(it) }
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
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.lsdlite"
        minSdk = 26
        targetSdk = 36
        versionCode = 27
        versionName = "0.6.0"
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

    // 只使用内嵌相机预览和本机二维码编解码，不依赖 Google 服务。
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")

    // 纯逻辑单测：不碰 Android 框架，能在 JVM 上直接跑（ReceiveServer.sanitize
    // 里的文件名清洗、Saver 的重名处理、MimeTypes 的扩展名推断都属于这类）。
    testImplementation("junit:junit:4.13.2")
    // 界面截图自检：Robolectric 原生图形模式把 Compose 画到 Bitmap，
    // 没有真机/模拟器时也能看到实际渲染效果。只在 test 里用，不进 APK。
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.6.1")
}

// 原开发工作区和公开源码的桌面端目录相差一级。Android 直接编译同一份 Rust 源码。
val desktop = rootDir.resolve("../desktop").canonicalFile
val remoteWorkspace = desktop.resolve("localsend-src").takeIf { it.resolve("Cargo.toml").isFile } ?: desktop
val remoteAbis = mapOf(
    "arm64-v8a" to "aarch64-linux-android",
    "armeabi-v7a" to "armv7-linux-androideabi",
    "x86_64" to "x86_64-linux-android",
)
val selectedAbis = providers.gradleProperty("ferryAbis").orNull?.split(',')?.map { it.trim() }?.toSet()
    ?: remoteAbis.keys
require(selectedAbis.isNotEmpty() && selectedAbis.all { it in remoteAbis }) {
    "ferryAbis 仅支持 ${remoteAbis.keys.joinToString()}"
}
// 避免 AndroidX 的 32 位 x86 辅助库让设备误判为支持缺少远程引擎的 ABI。
android.defaultConfig.ndk.abiFilters.addAll(selectedAbis)
val remoteTarget = layout.buildDirectory.dir("remote-cargo")
val sdkDirectory = androidComponents.sdkComponents.sdkDirectory
val remoteNdkVersion = android.ndkVersion
val cargoOffline = gradle.startParameter.isOffline
val cargoWorkers = gradle.startParameter.maxWorkerCount.coerceIn(1, 4).toString()
// 使用 Cargo 的单元分隔符编码，保留 Windows 路径中的空格。命令仅作用于本次子进程。
val remotePathMap = sdkDirectory.map { directory ->
    val home = File(System.getProperty("user.home"))
    val sdk = directory.asFile
    val roots = listOf(
        home to "user",
        File(System.getenv("CARGO_HOME") ?: home.resolve(".cargo").path) to "cargo",
        File(System.getenv("RUSTUP_HOME") ?: home.resolve(".rustup").path) to "rustup",
        sdk to "android-sdk",
        sdk.resolve("ndk/$remoteNdkVersion") to "android-ndk",
        rootDir.parentFile to "ferry",
        remoteWorkspace to "ferry/desktop",
        rootDir to "ferry/android",
    )
    roots.flatMap { (dir, label) ->
        val canonical = dir.canonicalFile
        setOf(canonical.path, canonical.invariantSeparatorsPath)
            .filter { canonical.parentFile != null && it.length > 3 }
            .map { it to label }
    }.toMap()
}
val remoteRustFlags = remotePathMap.map { paths ->
    val inherited = System.getenv("CARGO_ENCODED_RUSTFLAGS")?.split('\u001f')
        ?: System.getenv("RUSTFLAGS").orEmpty().split(Regex("\\s+"))
    // CARGO_ENCODED_RUSTFLAGS 优先级高于 CARGO_TARGET_*_RUSTFLAGS，须在同一列表保留 16 KiB 对齐。
    inherited.filter { it.isNotBlank() } + paths.map { (dir, label) -> "--remap-path-prefix=$dir=$label" } +
        listOf("-C", "link-arg=-Wl,-z,max-page-size=16384")
}
val nativeTasks = selectedAbis.map { abi ->
    val triple = remoteAbis.getValue(abi)
    tasks.register<Exec>("compileFerryRemote" + abi.replace("-", "").replace("_", "")) {
        inputs.files(remoteWorkspace.resolve("Cargo.toml"), remoteWorkspace.resolve("Cargo.lock"),
            remoteWorkspace.resolve("rust-toolchain.toml"), remoteWorkspace.resolve("app/assets/icon/ferry_icon.svg"))
        inputs.dir(remoteWorkspace.resolve("packages/ferry_remote"))
        inputs.property("ndk", remoteNdkVersion)
        inputs.property("rustFlags", remoteRustFlags)
        val library = remoteTarget.map { it.file("$triple/release/libferry_remote.so") }
        outputs.file(library)
        workingDir(remoteWorkspace)
        doFirst {
            val sdk = sdkDirectory.get().asFile
            val ndk = sdk.resolve("ndk/$remoteNdkVersion")
            val windows = System.getProperty("os.name").startsWith("Windows")
            val host = when {
                windows -> "windows-x86_64"
                System.getProperty("os.name").startsWith("Mac") -> "darwin-x86_64"
                else -> "linux-x86_64"
            }
            val bin = ndk.resolve("toolchains/llvm/prebuilt/$host/bin")
            val ndkTarget = triple.replace("armv7-", "armv7a-") + "26"
            val cc = bin.resolve(ndkTarget + "-clang" + if (windows) ".cmd" else "")
            val cxx = bin.resolve(ndkTarget + "-clang++" + if (windows) ".cmd" else "")
            val ar = bin.resolve(if (windows) "llvm-ar.exe" else "llvm-ar")
            check(cc.isFile && cxx.isFile && ar.isFile) { "缺少 Android NDK $remoteNdkVersion 的 $abi 工具链" }
            val suffix = triple.replace("-", "_")
            environment("CARGO_TARGET_${suffix.uppercase()}_LINKER", cc)
            environment("CARGO_ENCODED_RUSTFLAGS", remoteRustFlags.get().joinToString("\u001f"))
            environment("CC_$suffix", cc)
            environment("CXX_$suffix", cxx)
            environment("AR_$suffix", ar)
            environment("ANDROID_NDK_HOME", ndk)
            val cargo = System.getenv("CARGO") ?: "cargo"
            commandLine(cargo, "build", "--locked", "--release", "--jobs", cargoWorkers, "-p", "ferry_remote", "--target", triple,
                "--target-dir", remoteTarget.get().asFile)
            if (cargoOffline) args("--offline")
        }
        doLast {
            // ISO-8859-1 一一保留每个字节，可在任意二进制数据内定位 UTF-8 路径。
            val binary = library.get().asFile.readText(Charsets.ISO_8859_1)
            check(remotePathMap.get().keys.none { path ->
                binary.contains(path.toByteArray(Charsets.UTF_8).toString(Charsets.ISO_8859_1))
            }) { "$abi 远程库包含本机构建路径，已停止打包" }
            check(binary.contains("Java_com_lsdlite_remote_FerryNative_call")) { "$abi 远程库缺少 JNI 入口" }
        }
    }
}
nativeTasks.zipWithNext { previous, next -> next.configure { mustRunAfter(previous) } }
val ferryNativeLibraries = tasks.register<Sync>("ferryNativeLibraries") {
    dependsOn(nativeTasks)
    into(layout.buildDirectory.dir("generated/ferry-jni"))
    selectedAbis.forEach { abi ->
        from(remoteTarget.map { it.file("${remoteAbis.getValue(abi)}/release/libferry_remote.so") }) { into(abi) }
    }
}
android.sourceSets.getByName("main").jniLibs.srcDir(ferryNativeLibraries)
tasks.matching { it.name.matches(Regex("merge.+JniLibFolders")) }.configureEach {
    dependsOn(ferryNativeLibraries)
}
