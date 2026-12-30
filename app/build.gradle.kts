import org.jetbrains.kotlin.gradle.dsl.JvmTarget

import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    // No org.jetbrains.kotlin.android: AGP 9 built-in Kotlin covers it and
    // applying it would conflict.
    //
    // The Compose compiler plugin is a different matter — AGP refuses to configure a
    // module with `compose = true` unless it is applied. See the catalog for why its
    // version is pinned to 2.2.10.
    alias(libs.plugins.kotlin.compose)
}

// Signing material lives outside the build script and outside version control.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val newVersionCode = 118
val newVersionName = "1.2.0"

android {
    namespace = "com.purebrowser"
    compileSdk = libs.versions.compileSdk.get().toInt()
    compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()

    defaultConfig {
        applicationId = "com.purebrowser"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = newVersionCode
        versionName = newVersionName
        testInstrumentationRunner = "com.purebrowser.validation.NativeFilterInstrumentation"

        // Release ships arm64-v8a only; Android version and CPU ABI are separate limits.
        // Older devices with a 32-bit Android installation are not included. Overridable via
        // -Pmybrowser.abi so a debug build can add x86_64 for the emulator — Compose pulls
        // in libandroidx.graphics.path.so, so an arm64-only APK will not install there.
        ndk {
            abiFilters += providers.gradleProperty("mybrowser.abi").get()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
        }
    }

    androidResources {
        // Every client uses NO_COOKIES; DoH resolves both public and private names.
        // Neither supported path calls OkHttp's separate PSL asset loader.
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:CVS:thumbs.db:picasa.ini:*~:PublicSuffixDatabase.list"
        // Keep dependency translations aligned with the languages this browser offers.
        localeFilters += listOf("en", "zh", "b+zh+Hant")
    }

    dependenciesInfo {
        // Direct / IzzyOnDroid distribution does not attach Play dependency metadata.
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        // Off: the Compose migration deleted the last XML layout, so there is nothing to
        // generate bindings for.
        viewBinding = false
        // Requires org.jetbrains.kotlin.plugin.compose (applied above). AGP fails
        // configuration with "the Compose Compiler Gradle plugin is required when compose
        // is enabled" otherwise, even though it supplies the compiler coordinates itself.
        compose = true
        buildConfig = true
    }

    compileOptions {
        // AGP 9 defaults Java to 11; 17 to match the JDK toolchain.
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        // Full rule fixtures belong only to the instrumentation APK, never the browser APK.
        getByName("androidTest").assets.directories.add(rootProject.file("validation/fixtures/filter-lists").path)
        // Only package the checkout's generated Rust libraries.
        getByName("main").jniLibs.directories.apply {
            clear()
            add(layout.buildDirectory.dir("rustJniLibs").get().asFile.absolutePath)
        }
    }

    packaging {
        dex {
            // A directly distributed APK benefits from ZIP-compressed DEX. Android 10+
            // extracts it during installation; this trades install work and some installed
            // storage for a materially smaller download without changing runtime code.
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/*.version",
                "/META-INF/**/LICENSE.txt",
                // Options for GraalVM native-image, unused by Android.
                "/META-INF/native-image/okhttp/okhttp/native-image.properties",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                // Metadata read only by kotlin-reflect, which is not a dependency.
                // Only retain metadata needed at runtime; licenses are shipped as explicit assets.
                "**/*.kotlin_builtins",
                "**/*.kotlin_metadata",
                "**/*.kotlin_module",
            )
        }
        jniLibs {
            // Likewise compress the already stripped arm64 libraries in the APK. They are
            // extracted by PackageManager, which is supported by every target device.
            useLegacyPackaging = true
        }
    }

    lint {
        // A browser touches a lot of deprecated-but-necessary WebView surface.
        warningsAsErrors = false
        abortOnError = true
        // GradleDependency / AndroidGradlePluginVersion: versions pinned by lockfiles and CI matrix.
        // OldTargetApi: targetSdk intentionally stays 35 (see gradle/libs.versions.toml DLNA local-network note).
        // ChromeOsAbiSupport: release ships arm64-v8a only by policy; ChromeOS uses ARM translation.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "OldTargetApi", "ChromeOsAbiSupport")
    }

    testOptions {
        unitTests {
            // Robolectric needs the merged manifest and resource table; without this it
            // fails at startup with "No such manifest file: build/intermediates/...".
            isIncludeAndroidResources = true
            // Robolectric loads an Android runtime per worker, and a JVM allows only one
            // classloader to load libbrowser_native. Keep a single worker so all JNI tests
            // share the primary sdk=34/Application sandbox deterministically.
            all {
                it.maxHeapSize = "1024m"
                it.maxParallelForks = 1
            }
        }
    }
}

val pythonCommand = providers.environmentVariable("PYTHON").orNull?.takeIf { it.isNotBlank() }
    ?: if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "python" else "python3"

val browserAssets = layout.buildDirectory.dir("generated/browserAssets")
val installAssetTools = tasks.register<Exec>("installAssetTools") {
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.file("validation/package.json"), rootProject.file("validation/package-lock.json"))
    outputs.dir(rootProject.file("validation/node_modules"))
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "npm.cmd" else "npm",
        "ci", "--prefix", "validation", "--ignore-scripts", "--no-audit", "--no-fund")
}
val generateBrowserAssets = tasks.register<Exec>("generateBrowserAssets") {
    dependsOn(installAssetTools)
    inputs.dir(file("src/main/assets"))
    inputs.files(rootProject.file("scripts/build-assets.cjs"), rootProject.file("release/source.py"),
        rootProject.file("validation/package-lock.json"), rootProject.file(".gitignore"))
    outputs.dir(browserAssets)
    workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("scripts/build-assets.cjs").absolutePath,
        browserAssets.get().asFile.absolutePath, pythonCommand)
}
tasks.register<Exec>("testBrowserAssets") {
    group = "verification"
    description = "Runs the Node protocol tests against the packaged browser scripts."
    dependsOn(generateBrowserAssets)
    workingDir(rootProject.projectDir)
    environment("PURE_TEST_ASSETS", browserAssets.get().asFile.absolutePath)
    commandLine("node", "--test", "validation/node/*.test.cjs")
}
android.sourceSets.getByName("main").assets.directories.apply {
    clear()
    add(browserAssets.get().asFile.path)
}
tasks.matching {
    (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
        it.name.contains("Lint") || it.name.startsWith("lint")
}
    .configureEach {
        dependsOn(generateBrowserAssets)
    }

// Signed into the APK, so a same-version stale build cannot borrow a newer commit's CI result.
val releaseIdentity = layout.buildDirectory.dir("generated/releaseIdentity")
val generateReleaseIdentity = tasks.register<Exec>("generateReleaseIdentity") {
    workingDir(rootProject.projectDir)
    // Include untracked new sources in both delivery and device-test APKs.
    outputs.upToDateWhen { false }
    outputs.dir(releaseIdentity)
    commandLine(pythonCommand,
        rootProject.file("release/source.py").absolutePath,
        "--output", releaseIdentity.get().asFile.absolutePath,
        "--abi", providers.gradleProperty("mybrowser.abi").get())
}
android.sourceSets.getByName("main").assets.directories.add(releaseIdentity.get().asFile.path)
tasks.matching { it.name in setOf("mergeReleaseAssets", "mergeDebugAssets") || it.name.contains("lint", ignoreCase = true) }
    .configureEach { dependsOn(generateReleaseIdentity) }

// AGP 9: top-level kotlin block replaces android.kotlinOptions.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // Warnings stay warnings; a browser has unavoidable deprecated API use.
        allWarningsAsErrors.set(false)
        // Shared Material tooltips and controls use the experimental API of the pinned BOM.
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }
}

// Rust builds share the same entry point with standalone builds.
val rustDir = rootProject.file("rust")
val isWindowsHost = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

// Delivery-only resource-name compaction and compression; normal assemble tasks stay fast.
tasks.register<Exec>("optimizeReleaseApk") {
    dependsOn("assembleRelease")
    val apk = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    val output = layout.buildDirectory.file("outputs/apk/optimized/release/app-release.apk")
    workingDir(rootProject.projectDir)
    inputs.file(apk)
    inputs.files(rootProject.file("release/optimize.py"), rootProject.file("release/prepare.py"),
        rootProject.file("scripts/androidhost.py"))
    outputs.file(output)
    if (keystoreProps.isNotEmpty()) {
        environment("PURE_APK_KEYSTORE", rootProject.file(keystoreProps.getProperty("storeFile")).absolutePath)
        environment("PURE_APK_KEY_ALIAS", keystoreProps.getProperty("keyAlias"))
        environment("PURE_APK_STORE_PASSWORD", keystoreProps.getProperty("storePassword"))
        environment("PURE_APK_KEY_PASSWORD", keystoreProps.getProperty("keyPassword"))
    }
    commandLine(
        pythonCommand,
        rootProject.file("release/optimize.py").absolutePath,
        "--apk", apk.get().asFile.absolutePath, "--output", output.get().asFile.absolutePath,
    )
}

// An Exec task does not run through a login shell, so PATH additions from a shell profile are
// not guaranteed to be visible. Name the rustup locations on this host instead of assuming the
// macOS toolchain directory.
val rustupHome = System.getenv("RUSTUP_HOME") ?: (System.getProperty("user.home") + "/.rustup")
val cargoHome = System.getenv("CARGO_HOME") ?: (System.getProperty("user.home") + "/.cargo")

// rustup installs the default toolchain as stable-<host triple>. Unknown combinations fall back
// to the shim directory, which still resolves cargo the same way a shell would.
fun rustHostTriple(): String? {
    val cpu = when (System.getProperty("os.arch").lowercase()) {
        "aarch64", "arm64" -> "aarch64"
        "x86_64", "amd64" -> "x86_64"
        else -> return null
    }
    val os = System.getProperty("os.name").lowercase()
    return when {
        os.startsWith("mac") || os.startsWith("darwin") -> "$cpu-apple-darwin"
        os.startsWith("linux") -> "$cpu-unknown-linux-gnu"
        os.startsWith("windows") -> "$cpu-pc-windows-msvc"
        else -> null
    }
}

fun rustPathEntries(): List<String> = buildList {
    // The shim directory comes first because it resolves whatever toolchain rustup considers
    // current, exactly as a shell would. A pinned toolchain (CI installs a versioned one and adds
    // the Android targets to it) would otherwise be shadowed by a same-named "stable-<triple>"
    // toolchain that happens to exist on the machine but has no Android target installed.
    add("$cargoHome/bin")
    rustHostTriple()?.let { add("$rustupHome/toolchains/stable-$it/bin") }
}.filter { File(it).isDirectory }

// A bare "bash" on Windows resolves to the WSL launcher in C:\Windows\System32, which fails with
// "Windows Subsystem for Linux has no installed distributions". Git for Windows provides the
// POSIX shell the Rust scripts need; override with -Pmybrowser.bash or PURE_BASH.
fun resolveBash(): String {
    val override = providers.gradleProperty("mybrowser.bash").orNull ?: System.getenv("PURE_BASH")
    if (!override.isNullOrBlank()) return override
    if (!isWindowsHost) return "bash" // PATH lookup keeps the macOS and Linux behavior unchanged
    val candidates = listOfNotNull(
        System.getenv("ProgramFiles")?.let { "$it\\Git\\bin\\bash.exe" },
        System.getenv("ProgramFiles(x86)")?.let { "$it\\Git\\bin\\bash.exe" },
        System.getenv("LocalAppData")?.let { "$it\\Programs\\Git\\bin\\bash.exe" },
    )
    return candidates.firstOrNull { File(it).isFile } ?: "bash"
}

val bashShell = resolveBash()

// Arguments reach the shell and native cargo as separate argv entries, so spaces in the home
// directory are safe; forward slashes are understood by both the MSYS shell and native tools.
fun shellPath(file: File): String = file.absolutePath.replace('\\', '/')

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    group = "build"
    description = "Cross-compiles application Rust modules for each configured ABI."

    val abiProp = providers.gradleProperty("mybrowser.abi").orElse("arm64-v8a")
    val abis = abiProp.map { it.split(',').map { s -> s.trim() }.filter { it.isNotEmpty() } }
    val outDir = layout.buildDirectory.dir("rustJniLibs")

    inputs.dir(rustDir.resolve("browser_native"))
    inputs.dir(rustDir.resolve("adblock/src"))
    inputs.dir(rustDir.resolve("url_utils/src"))
    inputs.dir(rustDir.resolve("site_identity"))
    inputs.files(
        rustDir.resolve("adblock/Cargo.toml"), rustDir.resolve("url_utils/Cargo.toml"),
        rustDir.resolve("Cargo.toml"), rustDir.resolve("Cargo.lock"),
        rustDir.resolve("build.sh"), rustDir.resolve("build-abis.sh"),
        rustDir.resolve("resolve-android-ndk.sh"),
    )
    inputs.property("abis", abis)
    inputs.property("androidApi", libs.versions.minSdk.get())
    val filterOpt = providers.gradleProperty("mybrowser.filterOpt").orElse("")
    inputs.property("filterOpt", filterOpt)
    outputs.dir(outDir)

    workingDir(rustDir)
    val hostPath = rustPathEntries().joinToString(File.pathSeparator)
    val inheritedPath = System.getenv("PATH").orEmpty()
    environment(
        "PATH",
        if (hostPath.isEmpty()) inheritedPath else "$hostPath${File.pathSeparator}$inheritedPath",
    )
    environment("RUSTUP_HOME", rustupHome)
    environment("CARGO_HOME", cargoHome)
    environment("PURE_FILTER_OPT", filterOpt.get())
    environment("PURE_JNI_OUTPUT_ROOT", shellPath(outDir.get().asFile))
    // The ABI loop lives in a file: a multi-line "bash -c" script does not survive the Windows
    // command line, where its embedded quotes split the argument.
    commandLine(listOf(bashShell, shellPath(rustDir.resolve("build-abis.sh"))) + abis.get())
}

// mergeJniLibFolders is the first task that reads the staged .so, so hooking every
// variant's copy of it covers debug and release without naming them.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(cargoBuild) }

// Exercise the real JNI integration on the development host as well as in emulator runs.
val hostTestJni = layout.buildDirectory.dir("hostTestJni")
val cargoBuildHostTests = tasks.register<Exec>("cargoBuildHostTests") {
    inputs.dir(rustDir.resolve("site_identity"))
    inputs.dir(rustDir.resolve("browser_native"))
    inputs.dir(rustDir.resolve("adblock/src"))
    inputs.dir(rustDir.resolve("url_utils/src"))
    inputs.files(rustDir.resolve("Cargo.toml"), rustDir.resolve("Cargo.lock"),
        rustDir.resolve("adblock/Cargo.toml"), rustDir.resolve("url_utils/Cargo.toml"),
        rustDir.resolve("build-host-tests.sh"))
    outputs.dir(hostTestJni)
    workingDir(rustDir)
    val hostPath = rustPathEntries().joinToString(File.pathSeparator)
    val inheritedPath = System.getenv("PATH").orEmpty()
    environment(
        "PATH",
        if (hostPath.isEmpty()) inheritedPath else "$hostPath${File.pathSeparator}$inheritedPath",
    )
    environment("RUSTUP_HOME", rustupHome)
    environment("CARGO_HOME", cargoHome)
    commandLine(
        bashShell,
        shellPath(rustDir.resolve("build-host-tests.sh")),
        shellPath(hostTestJni.get().asFile),
    )
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(cargoBuildHostTests)
    inputs.dir(hostTestJni)
    systemProperty("java.library.path", hostTestJni.get().asFile.absolutePath)
}

// A JVM allows one classloader to load libbrowser_native, and every distinct Robolectric sandbox
// (custom Application, shadows, another SDK) is its own classloader. Classes that use ONLY a single
// plain sdk=34 / Application sandbox (with no method-level @Config overrides) can therefore run in
// several forked JVMs, while multi-@Config / custom-Application / custom-shadow / non-Robolectric
// classes stay in one serial JVM exactly as `testDebugUnitTest` runs them.
// `testDebugUnitTest` itself is unchanged for `--tests` filtering; `testDebugUnitTestFast` runs three
// disjoint buckets in parallel: plain Robolectric classes (multi-fork), App::class Robolectric classes
// (dedicated single fork), and the remaining serial/JNI/multi-SDK classes (single fork).
// Using a Gradle ValueSource ensures Configuration Cache re-evaluates the source scan on every build
// and invalidates automatically when test files are added, deleted, renamed, or change @Config.
abstract class RobolectricTestGroupsSource :
    org.gradle.api.provider.ValueSource<Map<String, List<String>>, RobolectricTestGroupsSource.Parameters> {
    interface Parameters : org.gradle.api.provider.ValueSourceParameters {
        val testSourceDir: org.gradle.api.file.DirectoryProperty
    }

    override fun obtain(): Map<String, List<String>> {
        val root = parameters.testSourceDir.get().asFile
        if (!root.isDirectory) return mapOf("parallel" to emptyList(), "app" to emptyList())
        val runWithPattern = Regex("""@RunWith\s*\(\s*RobolectricTestRunner::class\s*\)""")
        val configCallPattern = Regex("""@Config\s*\(""")
        val declarationPattern = Regex(
            """@Config\(([^)]*)\)\s*\r?\n(?:\s*@\w[\w.]*(?:\([^)]*\))?\s*\r?\n)*\s*(?:internal |private )?(?:open )?class (\w+)""",
        )
        val plainConfig = Regex(
            """\s*sdk\s*=\s*\[34],\s*application\s*=\s*(?:android\.app\.)?Application::class(?:,\s*qualifiers\s*=\s*"[^"]*")?\s*""",
        )
        val appConfig = Regex(
            """\s*sdk\s*=\s*\[34]\s*,\s*application\s*=\s*(?:com\.purebrowser\.)?App::class(?:\s*,\s*(?:qualifiers\s*=\s*"[^"]*"|shadows\s*=\s*\[[^\]]*]))*\s*,?\s*""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val packagePattern = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
        val parallel = mutableListOf<String>()
        val app = mutableListOf<String>()
        for (source in root.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val text = source.readText()
            if (runWithPattern.findAll(text).count() != 1) continue
            // Any method-level @Config creates a second Robolectric sandbox classloader inside the class
            // and stays in the serial bucket.
            if (configCallPattern.findAll(text).count() != 1) continue
            val declaration = declarationPattern.find(text) ?: continue
            val pkg = packagePattern.find(text)?.groupValues?.get(1) ?: continue
            val fqn = pkg + "." + declaration.groupValues[2]
            val configArgs = declaration.groupValues[1]
            when {
                plainConfig.matches(configArgs) -> parallel += fqn
                appConfig.matches(configArgs) -> app += fqn
            }
        }
        return mapOf("parallel" to parallel.sorted(), "app" to app.sorted())
    }
}

val robolectricTestGroupsProvider = providers.of(RobolectricTestGroupsSource::class) {
    parameters.testSourceDir.set(layout.projectDirectory.dir("src/test/java"))
}

afterEvaluate {
    val baseline = tasks.named<org.gradle.api.tasks.testing.Test>("testDebugUnitTest")
    fun clone(name: String, maxForks: Int, include: List<String>?, exclude: List<String>?) =
        tasks.register<org.gradle.api.tasks.testing.Test>(name) {
            group = "verification"
            val source = baseline.get()
            // Keep Test's native classpath/testClassesDirs sensitivities intact, and add ONLY AGP's
            // Robolectric resource/asset/manifest/config outputs so resource/asset/manifest-only edits
            // invalidate up-to-date and build-cache checks cleanly.
            inputs.files(
                tasks.named("mergeDebugAssets"),
                tasks.named("processDebugUnitTestManifest"),
                tasks.named("packageDebugUnitTestForUnitTest"),
                tasks.named("generateDebugUnitTestConfig"),
            ).withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
            testClassesDirs = source.testClassesDirs
            classpath = source.classpath
            // AGP hands Robolectric its resource/manifest locations through the baseline task.
            systemProperties(source.systemProperties)
            jvmArgs(source.jvmArgs ?: emptyList<String>())
            jvmArgumentProviders.addAll(source.jvmArgumentProviders)
            maxHeapSize = "1024m"
            maxParallelForks = maxForks
            if (include != null) {
                check(include.isNotEmpty()) { "$name matched no test classes" }
                include.forEach { filter.includeTestsMatching(it) }
                filter.isFailOnNoMatchingTests = true
            }
            exclude?.forEach { filter.excludeTestsMatching(it) }
        }
    val groups = robolectricTestGroupsProvider.get()
    val plainTests = groups.getValue("parallel")
    val appTests = groups.getValue("app")
    check(plainTests.intersect(appTests.toSet()).isEmpty()) { "Test groups must be disjoint" }
    val parallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    val parallelTests = clone("testDebugUnitTestParallel", maxForks = parallelForks, include = plainTests, exclude = null)
    val appClassTests = clone("testDebugUnitTestApp", maxForks = 1, include = appTests, exclude = null)
    val serialTests = clone("testDebugUnitTestSerial", maxForks = 1, include = null, exclude = plainTests + appTests)
    tasks.register("testDebugUnitTestFast") {
        group = "verification"
        description = "Runs the same unit tests as testDebugUnitTest across disjoint parallel, App, and serial buckets."
        dependsOn(parallelTests, appClassTests, serialTests)
    }
}

dependencies {
    implementation(libs.commonmark)
    implementation(libs.commonmark.tables)
    implementation(libs.zxing.core)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.okhttp.doh)
    implementation(libs.coroutines.android)

    // Compose. Every androidx.compose.* dependency takes its version from the BOM.
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.coroutines.test)
    // Robolectric 4.16 brings ASM 9.8, which cannot parse classes produced by JDK 26.
    // Pin the complete ASM family together for host-side tests; it is not packaged in the
    // Android application.
    testImplementation(libs.asm)
    testImplementation(libs.asm.commons)
    testImplementation(libs.asm.tree)
    testImplementation(libs.asm.util)
}

// Commit resolved versions as well as the catalog; upgrades explicitly refresh the lock.
dependencyLocking { lockAllConfigurations() }
