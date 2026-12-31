import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.nio.file.Files
import java.nio.file.LinkOption


plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.github.jk1.dependency-license-report")
}


val betaVersionCode = providers.gradleProperty("sereaBetaVersionCode").orNull?.toIntOrNull()
if (betaVersionCode != null && betaVersionCode !in 2..2_100_000_000) {
    error("-PsereaBetaVersionCode must be in 2..2100000000.")
}
val privateVersionCodeText = providers.gradleProperty("sereaPrivateBetaVersionCode").orNull
val privateBetaVersionCode = privateVersionCodeText?.toIntOrNull()?.takeIf { it in 2..2_100_000_000 } ?: 2

val betaValidationHarness = providers.gradleProperty("sereaPersonalBetaValidationHarness").orNull == "true"
// Opt-in is local to the Owner's private Beta invocation. Missing input keeps OAuth compiled off.
val ownerPrivateBetaGoogleEnabled =
    providers.environmentVariable("SEREA_OWNER_PRIVATE_BETA_GOOGLE_OAUTH_ENABLED").orNull == "true"
// The HTTP transport gate is independent from OAuth and is consumed only by privateBeta below.
// Missing or any non-exact "true" value keeps the provider on Fake.
val privateBetaGoogleCalendarHttpEnabled =
    providers.environmentVariable("SEREA_PRIVATE_GOOGLE_CALENDAR_HTTP_ENABLED").orNull == "true"
val ciBuild = providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true) ||
        providers.environmentVariable("GITHUB_ACTIONS").orNull.equals("true", ignoreCase = true)
val privateBetaRequested = gradle.startParameter.taskNames.any { it.contains("PrivateBeta", ignoreCase = true) }
// CI may compile and run this exact no-secret JVM unit-test variant. Every other
// CI invocation leaves the Private Beta variant disabled, and packaging tasks are rejected.
val privateBetaUnitTestFilterArgs = setOf(
    "--tests",
    "app.serea.android.googleauth.PrivateBuildOAuthGateTest",
    "app.serea.android.googleauth.PrivateBuildOAuthGateTest.httpGateIsPrivateOnlyAndIndependentFromOAuthGate",
    "app.serea.android.googleauth.PrivateGoogleConsentResultTest",
    "app.serea.android.googleauth.PrivateGoogleGatewayOperationsTest",
)
val requestedTaskNames = gradle.startParameter.taskNames.filterNot { it in privateBetaUnitTestFilterArgs }
val privateBetaUnitTestOnlyInvocation = gradle.startParameter.taskNames.isNotEmpty() &&
        requestedTaskNames.isNotEmpty() &&
        requestedTaskNames.all { it.substringAfterLast(':') == "testPrivateBetaUnitTest" }
if (privateBetaRequested && ciBuild && !privateBetaUnitTestOnlyInvocation) {
    error("CI may only run the isolated Private Beta unit-test task; packaging is local-only.")
}
val embeddedCoreOptIn = providers.gradleProperty("sereaEmbeddedCore").orNull == "true"
val syntheticMemoryIntegrationDev = providers.gradleProperty("sereaEmbeddedCoreSyntheticMemoryIntegrationDev").orNull == "true"
check(!syntheticMemoryIntegrationDev || embeddedCoreOptIn) {
    "Synthetic Memory integration requires Embedded Core."
}
val embeddedCoreSignedDiagnostic = providers.gradleProperty("sereaEmbeddedCoreSignedDiagnostic").orNull == "true"
val embeddedCoreCiSigning = providers.gradleProperty("sereaEmbeddedCoreCiSigning").orNull == "true"
check(!embeddedCoreCiSigning || (ciBuild && embeddedCoreOptIn && !embeddedCoreSignedDiagnostic)) {
    "CI Embedded Core signing is limited to explicit disposable debug-signed builds."
}

// Local, disposable embedded-Core package per campaign on a persistent emulator.
// Existing CI and product packages remain unchanged without explicit opt-in.
val s1bCampaign = providers.gradleProperty("sereaEmbeddedCoreCampaign").orNull
if (s1bCampaign != null) {
    check(Regex("s1b[a-f0-9]{10}").matches(s1bCampaign)) {
        "sereaEmbeddedCoreCampaign must match s1b plus ten lowercase hex digits."
    }
    check(embeddedCoreOptIn && embeddedCoreSignedDiagnostic && !ciBuild) {
        "S1B campaign namespace requires local embedded Core + disposable signing opt-ins, never CI."
    }
}
val s1bCampaignPackage = s1bCampaign?.let { "app.serea.android.isolated.$it" }
// The trial build for trying task proposals by hand. Its own application ID and data,
// the ordinary screens, a fixed reply in place of AI, and no network permission.
val taskProposalTrial = providers.gradleProperty("sereaTaskProposalTrial").orNull == "true"
check(!taskProposalTrial || (embeddedCoreOptIn && !syntheticMemoryIntegrationDev && s1bCampaign == null &&
        !embeddedCoreSignedDiagnostic && !embeddedCoreCiSigning)) {
    "The task proposal trial requires sereaEmbeddedCore=true and no other Embedded Core option."
}
check(!syntheticMemoryIntegrationDev || s1bCampaign == null) {
    "Synthetic Memory integration requires the isolated CI app manifest, never an S1B campaign package."
}
// Local campaign signing reads the Owner-managed Keychain entry into memory only.
// No password is accepted via project properties, command arguments, or files.
fun s1bDiagnosticKeyStore(): File {
    val configured = providers.environmentVariable("SEREA_S1B_DIAGNOSTIC_KEYSTORE").orNull
        ?: error("S1B diagnostic keystore environment path is unavailable.")
    val supplied = File(configured)
    check(!Files.isSymbolicLink(supplied.toPath()) &&
        Files.isRegularFile(supplied.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        "S1B diagnostic keystore must be an existing regular file, not a symlink."
    }
    return supplied.canonicalFile
}
fun s1bDiagnosticKeychainPassword(): String {
    check(System.getProperty("os.name") == "Mac OS X") { "S1B signing requires macOS Keychain." }
    val process = ProcessBuilder(
        "/usr/bin/security", "find-generic-password", "-s", "serea-s1b-diagnostic-2026",
        "-a", System.getProperty("user.name"), "-w"
    ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val password = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { "S1B diagnostic Keychain entry unavailable or access denied." }
    val value = password.removeSuffix("\n").removeSuffix("\r")
    check(value.isNotEmpty() && !value.contains('\n') && !value.contains('\r')) {
        "S1B diagnostic Keychain entry is empty or malformed."
    }
    return value
}
check(!embeddedCoreSignedDiagnostic || embeddedCoreOptIn) { "Diagnostic signing requires sereaEmbeddedCore=true." }
// Proposed local offline diagnostic lane; ordinary builds unchanged.
val offlineDiagnostic = providers.gradleProperty("sereaEmbeddedCoreOffline").orNull == "true"
check(!offlineDiagnostic || (embeddedCoreOptIn && embeddedCoreSignedDiagnostic &&
    s1bCampaign != null && !ciBuild && gradle.startParameter.isOffline)) {
    "Offline diagnostic requires local signed campaign and Gradle offline mode."
}
val offlineCargoTarget = if (offlineDiagnostic) {
    providers.gradleProperty("sereaOfflineCargoTargetDir").orNull
        ?: error("Missing reviewed offline Cargo target directory.")
} else null
val offlineRustToolchain = if (offlineDiagnostic) {
    providers.gradleProperty("sereaOfflineRustToolchain").orNull
        ?: error("Missing reviewed installed Rust toolchain.")
} else null
val reviewedOfflineCargoTarget = if (offlineDiagnostic) {
    val cargoConfig = rootProject.projectDir.parentFile.resolve(".cargo/config.toml")
    check(cargoConfig.isFile) { "Worktree-local .cargo/config.toml is required for offline S1B builds." }
    var inBuildSection = false
    val targetDirSettings = mutableListOf<String>()
    cargoConfig.readLines().forEach { rawLine ->
        val line = rawLine.substringBefore('#').trim()
        if (line.startsWith("[")) {
            inBuildSection = line == "[build]"
        } else if (inBuildSection && line.startsWith("target-dir")) {
            val value = Regex("""target-dir\s*=\s*"([^"]+)"""").matchEntire(line)?.groupValues?.get(1)
            check(value != null) { "Worktree-local Cargo target-dir is malformed." }
            targetDirSettings += value
        }
    }
    check(targetDirSettings.size == 1) { "Worktree-local Cargo config must contain exactly one [build].target-dir." }
    val rawConfiguredTarget = File(targetDirSettings.single())
    val configuredOfflineTarget = (if (rawConfiguredTarget.isAbsolute) rawConfiguredTarget
        else rootProject.projectDir.parentFile.resolve(rawConfiguredTarget)).canonicalFile
    val requestedOfflineTarget = File(checkNotNull(offlineCargoTarget))
    check(requestedOfflineTarget.canonicalFile == configuredOfflineTarget && configuredOfflineTarget.isDirectory) {
        "Offline Cargo target must exactly match the existing worktree-local Cargo target directory."
    }
    configuredOfflineTarget
} else null

// A signed S1B invocation may only package the target/test APK pair. It cannot
// install, connect, execute tests, or run any Android runtime task.
val s1bSignedBuildOnlyTaskNames = setOf(
    ":app:assembleIsolated",
    ":app:assembleIsolatedAndroidTest",
)
if (offlineDiagnostic || embeddedCoreSignedDiagnostic) {
    check(offlineDiagnostic && embeddedCoreSignedDiagnostic) {
        "S1B offline packaging requires the isolated signed build-only lane."
    }
    check(requestedTaskNames.size == s1bSignedBuildOnlyTaskNames.size &&
        requestedTaskNames.toSet() == s1bSignedBuildOnlyTaskNames) {
        "S1B signed diagnostic permits only the isolated target/test APK assembly tasks."
    }
}

val isolatedNativeRuntimeOptIn = providers.gradleProperty("sereaIsolatedNativeRuntime").orNull == "true"
if (embeddedCoreOptIn && (isolatedNativeRuntimeOptIn || betaValidationHarness ||
        providers.gradleProperty("sereaUpdateCompatibilityTest").orNull == "true")) {
    error("Embedded Core diagnostics cannot be combined with other diagnostic opt-ins.")
}
val nativeIsolationVerifierOnly = gradle.startParameter.taskNames.isNotEmpty() &&
        gradle.startParameter.taskNames.all { it.substringAfterLast(':') == "verifyLocalNativeRuntimeVariantIsolation" }
val nativeRuntimeAbi = providers.gradleProperty("sereaNativeRuntimeAbi").orNull ?: "x86_64"
val llamaCppSource = if (isolatedNativeRuntimeOptIn && !nativeIsolationVerifierOnly) {
    providers.gradleProperty("sereaLlamaCppSource").orNull
        ?: providers.environmentVariable("SEREA_LLAMA_CPP_SOURCE").orNull
        ?: error("Native diagnostic requires -PsereaLlamaCppSource=<pinned clean checkout>.")
} else null
if (isolatedNativeRuntimeOptIn && nativeRuntimeAbi !in setOf("x86_64", "arm64-v8a")) {
    error("sereaNativeRuntimeAbi must be x86_64 or arm64-v8a.")
}
val nativeEnabledBuildTypes = mutableSetOf<String>()
val nativeDisabledBuildTypes = mutableSetOf<String>()
val updateCompatibilityTest = providers.gradleProperty("sereaUpdateCompatibilityTest").orNull == "true"
val updateTestVersionCode = providers.gradleProperty("sereaVersionCode").orNull?.toIntOrNull()
val updateTestStorePath = providers.environmentVariable("SEREA_UPDATE_TEST_KEYSTORE_PATH").orNull
val updateTestStorePassword = providers.environmentVariable("SEREA_UPDATE_TEST_STORE_PASSWORD").orNull
val updateTestKeyAlias = providers.environmentVariable("SEREA_UPDATE_TEST_KEY_ALIAS").orNull
val updateTestKeyPassword = providers.environmentVariable("SEREA_UPDATE_TEST_KEY_PASSWORD").orNull
val updateTestSigningInputsReady = listOf(
    updateTestStorePath, updateTestStorePassword, updateTestKeyAlias, updateTestKeyPassword,
).all { !it.isNullOrBlank() }

if (updateCompatibilityTest && !updateTestSigningInputsReady) {
    error("The isolated update compatibility variant requires its disposable test keystore inputs.")
}
if (updateCompatibilityTest && (updateTestVersionCode == null || updateTestVersionCode <= 0)) {
    error("The isolated update compatibility variant requires a positive -PsereaVersionCode.")
}

android {
    namespace = "app.serea.android"
    compileSdk = 35
    testBuildType = "isolated"

    buildFeatures { buildConfig = true }
    if (isolatedNativeRuntimeOptIn && !nativeIsolationVerifierOnly) ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "app.serea.android"
        minSdk = 26
        targetSdk = 35
        versionCode = updateTestVersionCode ?: 1
        versionName = "0.1.0-demo"
        // The Native diagnostic runs only the no-model JNI contract on a disposable emulator.
        // Keep the campaign-gated Formal runner for every ordinary app/test build.
        testInstrumentationRunner = if (isolatedNativeRuntimeOptIn) {
            "androidx.test.runner.AndroidJUnitRunner"
        } else {
            "app.serea.android.SereaIsolatedAndroidJUnitRunner"
        }
        if (s1bCampaign != null) {
            testInstrumentationRunnerArguments["sereaS1bCampaign"] = s1bCampaign
        }
        buildConfigField("boolean", "LOCAL_NATIVE_RUNTIME_ENABLED", "false")
        buildConfigField("boolean", "OWNER_PRIVATE_BETA_GOOGLE_OAUTH_ENABLED", "false")
        buildConfigField("boolean", "PRIVATE_GOOGLE_AUTH_UI_ENABLED", "false")
        buildConfigField("boolean", "PRIVATE_GOOGLE_CALENDAR_HTTP_ENABLED", "false")
        if (embeddedCoreOptIn) ndk { abiFilters += setOf("arm64-v8a", "x86_64") }
        if (isolatedNativeRuntimeOptIn && !nativeIsolationVerifierOnly) {
            ndk { abiFilters += nativeRuntimeAbi }
            externalNativeBuild {
                cmake {
                    arguments += "-DLLAMA_SRC=$llamaCppSource"
                    // JNI progress and failure injection are compiled only when the explicit
                    // isolated Native diagnostic opt-in is active. Product variants stay off.
                    arguments += "-DSEREA_NATIVE_JNI_TEST_SEAMS=ON"
                }
            }
        }
    }

    signingConfigs {
        if (embeddedCoreSignedDiagnostic) {
            create("embeddedCoreDisposable") {
                check(s1bCampaign != null) { "Diagnostic signing requires an isolated campaign." }
                check(!gradle.startParameter.isConfigurationCacheRequested) {
                    "S1B diagnostic signing forbids configuration cache."
                }
                storeFile = s1bDiagnosticKeyStore()
                storeType = "PKCS12"
                val secret = s1bDiagnosticKeychainPassword()
                storePassword = secret
                keyAlias = "serea-s1b-diagnostic-2026"
                keyPassword = secret
            }
        }
        if (updateTestSigningInputsReady) {
            create("ephemeralUpdateTest") {
                storeFile = file(checkNotNull(updateTestStorePath))
                storeType = "PKCS12"
                storePassword = checkNotNull(updateTestStorePassword)
                keyAlias = checkNotNull(updateTestKeyAlias)
                keyPassword = checkNotNull(updateTestKeyPassword)
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = if (updateCompatibilityTest) ".updatecompat" else ".demo"
            if (updateCompatibilityTest) signingConfig = signingConfigs.getByName("ephemeralUpdateTest")
        }
        create("isolated") {
            initWith(getByName("debug"))
            // Instrumentation's process-death harness uses `run-as` to inspect this app's
            // private database, so the disposable isolated target must remain debuggable.
            applicationIdSuffix = when {
                s1bCampaign != null -> ".isolated.$s1bCampaign"
                taskProposalTrial -> ".isolated.trial"
                else -> ".isolated"
            }
            manifestPlaceholders["sereaS1bCampaignPackage"] = s1bCampaignPackage ?: "disabled"
            // Signing is a separate explicit diagnostic-only opt-in using a disposable local key.
            if (embeddedCoreOptIn) signingConfig = when {
                embeddedCoreSignedDiagnostic -> signingConfigs.getByName("embeddedCoreDisposable")
                // The machine's own debug key, so that the Owner can install the trial build.
                embeddedCoreCiSigning || taskProposalTrial -> signingConfigs.getByName("debug")
                else -> null
            }
            matchingFallbacks += listOf("debug")
            buildConfigField(
                "boolean",
                "LOCAL_NATIVE_RUNTIME_ENABLED",
                isolatedNativeRuntimeOptIn.toString(),
            )
            buildConfigField("String", "LOCAL_NATIVE_RUNTIME_EXPECTED_ABI", "\"$nativeRuntimeAbi\"")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("beta") {
            initWith(getByName("release"))
            applicationIdSuffix = ".beta"
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "OWNER_PRIVATE_BETA_GOOGLE_OAUTH_ENABLED", "false")
            buildConfigField("boolean", "PRIVATE_GOOGLE_AUTH_UI_ENABLED", "false")
            buildConfigField("boolean", "PRIVATE_GOOGLE_CALENDAR_HTTP_ENABLED", "false")
            signingConfig = null
        }
        create("privateBeta") {
            initWith(getByName("beta"))
            // initWith copies beta's signing config; clear it before applying the
            // independent Private-only configuration. There is no Public fallback.
            signingConfig = null
            applicationIdSuffix = ".privatebeta"
            matchingFallbacks += listOf("beta", "release")
            buildConfigField(
                "boolean",
                "OWNER_PRIVATE_BETA_GOOGLE_OAUTH_ENABLED",
                ownerPrivateBetaGoogleEnabled.toString(),
            )
            buildConfigField("boolean", "PRIVATE_GOOGLE_AUTH_UI_ENABLED", "true")
            buildConfigField(
                "boolean",
                "PRIVATE_GOOGLE_CALENDAR_HTTP_ENABLED",
                privateBetaGoogleCalendarHttpEnabled.toString(),
            )
            signingConfig = null
        }
    }
    if (isolatedNativeRuntimeOptIn && !nativeIsolationVerifierOnly) {
        externalNativeBuild {
            cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.31.6" }
        }
    }

    sourceSets {
        // Instrumentation and the process-death harness use a separate Android
        // application ID and therefore a separate app-private DB/Preferences area.
        getByName("isolated") {
            java.srcDir("src/debug/java")
            manifest.srcFile(when {
                s1bCampaign != null -> "src/s1bCampaign/AndroidManifest.xml"
                syntheticMemoryIntegrationDev -> "src/syntheticMemoryIntegrationDev/AndroidManifest.xml"
                else -> "src/isolated/AndroidManifest.xml"
            })
        }
        // The task-proposal gate is compiled only by unit tests here and by the
        // Embedded Core validation build below, so no normal APK contains it.
        getByName("testDebug") {
            java.srcDir("src/taskProposalCore/java")
            java.srcDir("src/taskProposalCoreUnitTest/java")
        }
        if (syntheticMemoryIntegrationDev) {
            getByName("androidTest") {
                java.srcDir("src/syntheticMemoryIntegrationDevAndroidTest/java")
            }
        }
        if (embeddedCoreOptIn) {
            getByName("isolated") {
                java.srcDir("src/embeddedCore/java")
                java.srcDir("src/taskProposalCore/java")
                java.srcDir("src/taskProposalTrial/java")
                if (syntheticMemoryIntegrationDev) {
                    java.srcDir("src/syntheticMemoryIntegrationDev/java")
                }
                java.srcDir(layout.buildDirectory.dir("generated/embeddedCore/kotlin"))
                jniLibs.srcDir(layout.buildDirectory.dir("generated/embeddedCore/jniLibs"))
            }
            getByName("androidTest") { java.srcDir("src/embeddedCoreAndroidTest/java") }
            if (s1bCampaign != null) {
                getByName("androidTest").manifest.srcFile("src/s1bCampaignAndroidTest/AndroidManifest.xml")
            }
            getByName("testIsolated") { java.srcDir("src/embeddedCoreUnitTest/java") }
        }
        if (isolatedNativeRuntimeOptIn) {
            // JNI ownership smoke tests are compiled only for the explicit native
            // diagnostic build; regular Formal instrumentation identities stay fixed.
            getByName("androidTest") {
                java.srcDir("src/nativeRuntimeDiagnosticAndroidTest/java")
            }
        }
        if (betaValidationHarness) {
            // Only the disposable-emulator verifier opts into the debug-only
            // process-death receiver. The protected signing workflow never sets this.
            getByName("beta") {
                java.srcDir("src/debug/java")
                manifest.srcFile("src/betaValidation/AndroidManifest.xml")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { abortOnError = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

androidComponents {
    // The trial screen is declared only where its classes are compiled.
    if (embeddedCoreOptIn) onVariants(selector().withBuildType("isolated")) { variant ->
        variant.sources.manifests.addStaticManifestFile(
            if (taskProposalTrial) "src/taskProposalTrial/AndroidManifest.xml"
            else "src/taskProposalTrialActivity/AndroidManifest.xml",
        )
    }
    beforeVariants(selector().all()) { variant ->
        if (ciBuild && variant.buildType == "privateBeta" && !privateBetaUnitTestOnlyInvocation) {
            variant.enable = false
        }
        if (embeddedCoreOptIn && variant.buildType != "isolated") variant.enable = false
        if (isolatedNativeRuntimeOptIn) {
            if (variant.buildType == "isolated") nativeEnabledBuildTypes += variant.buildType!!
            else {
                nativeDisabledBuildTypes += variant.buildType.orEmpty()
                variant.enable = false
            }
        }
    }
}

if (embeddedCoreOptIn) {
    val repoRoot = rootProject.projectDir.parentFile
    val buildDir = layout.buildDirectory.dir("generated/embeddedCore")
    val safePath = "/usr/bin:/bin:/usr/sbin:/sbin:/usr/local/bin:${System.getProperty("user.home")}/.cargo/bin"
    val ndkHome = providers.environmentVariable("ANDROID_NDK_HOME").orNull
        ?: "${System.getProperty("user.home")}/Library/Android/sdk/ndk/28.2.13676358"
    val cargoTargetOverride = providers.gradleProperty("sereaEmbeddedCoreCargoTargetDir").orNull?.let {
        File(it).canonicalFile.also { path ->
            check(path.isAbsolute) { "Embedded Core Cargo target directory must be absolute." }
        }
    }
    val rustBuild = tasks.register<Exec>("buildEmbeddedCoreRust") {
        workingDir = repoRoot
        environment.clear()
        environment("HOME", System.getProperty("user.home"))
        environment("PATH", safePath)
        environment("TMPDIR", System.getProperty("java.io.tmpdir"))
        environment("ANDROID_NDK_HOME", ndkHome)
        cargoTargetOverride?.let { environment("CARGO_TARGET_DIR", it.absolutePath) }
        environment("CARGO_BUILD_JOBS", if (offlineDiagnostic) "1" else "2")
        if (offlineDiagnostic) {
            environment("CARGO_NET_OFFLINE", "true")
            environment("CARGO_TARGET_DIR", checkNotNull(reviewedOfflineCargoTarget).absolutePath)
            environment("RUSTUP_TOOLCHAIN", checkNotNull(offlineRustToolchain))
        }
        val cargoArgs = mutableListOf("cargo", "ndk", "-t", "x86_64", "-t", "arm64-v8a", "-P", "26", "-o", buildDir.get().dir("jniLibs").asFile.absolutePath, "build", "-p", "serea-android-bridge", "--locked")
        if (offlineDiagnostic) cargoArgs.add("--offline")
        // Embedded Core is restricted to the isolated diagnostic variant above; keep the
        // native lifecycle gate out of every product build and available to its exact test.
        val embeddedCoreFeatures = mutableListOf("s1b-diagnostic", "task-proposal-dev")
        if (syntheticMemoryIntegrationDev) {
            check(!offlineDiagnostic) { "Synthetic Memory integration is unavailable in offline diagnostic builds." }
            embeddedCoreFeatures.add("chat-memory-synthetic-integration-dev")
        }
        cargoArgs.addAll(listOf("--features", embeddedCoreFeatures.joinToString(",")))
        commandLine(cargoArgs)
        if (offlineDiagnostic) {
            outputs.dir(buildDir.map { it.dir("jniLibs") })
            outputs.upToDateWhen { false }
        }
    }
    val bindings = tasks.register<Exec>("generateEmbeddedCoreBindings") {
        dependsOn(rustBuild)
        workingDir = repoRoot
        environment.clear()
        environment("HOME", System.getProperty("user.home"))
        environment("PATH", safePath)
        environment("TMPDIR", System.getProperty("java.io.tmpdir"))
        val generator = repoRoot.resolve("target/s1-tools/bin/uniffi-bindgen")
        doFirst {
            check(generator.isFile) { "Install uniffi-bindgen 0.32.2 under target/s1-tools first." }
            val command = ProcessBuilder(generator.absolutePath, "--version").redirectErrorStream(true)
            command.environment().clear()
            val process = command.start()
            val version = process.inputStream.bufferedReader().readText().trim()
            check(process.waitFor() == 0 && version == "uniffi-bindgen 0.32.2") {
                "Embedded Core requires uniffi-bindgen 0.32.2."
            }
        }
        commandLine(generator.absolutePath, "generate", "--library", buildDir.get().file("jniLibs/x86_64/libserea_android_bridge.so").asFile.absolutePath, "--language", "kotlin", "--out-dir", buildDir.get().dir("kotlin").asFile.absolutePath, "--no-format")
        if (offlineDiagnostic) {
            inputs.file(generator)
            inputs.file(buildDir.map { it.file("jniLibs/x86_64/libserea_android_bridge.so") })
            outputs.dir(buildDir.map { it.dir("kotlin") })
            outputs.upToDateWhen { false }
        }
    }
    tasks.configureEach {
        if (name == "preIsolatedBuild") dependsOn(bindings)
    }
}

if (offlineDiagnostic || embeddedCoreSignedDiagnostic) {
    gradle.taskGraph.addTaskExecutionGraphListener(
        object : org.gradle.api.execution.TaskExecutionGraphListener {
            override fun graphPopulated(graph: org.gradle.api.execution.TaskExecutionGraph) {
                val requested = graph.allTasks.map { it.path }.toSet()
                check(s1bSignedBuildOnlyTaskNames.all { it in requested }) {
                    "S1B signed diagnostic build graph omitted an APK assembly task."
                }
                val runtimeTasks = graph.allTasks.filter { task ->
                    val name = task.name.lowercase()
                    name.startsWith("install") || name.startsWith("uninstall") ||
                        name.startsWith("connected") || name.startsWith("device") || name.startsWith("test")
                }
                check(runtimeTasks.isEmpty()) {
                    "S1B signed diagnostic build-only graph contains runtime tasks: ${runtimeTasks.map { it.path }}"
                }
            }
        },
    )
}

tasks.register("verifyLocalNativeRuntimeVariantIsolation") {
    group = "verification"
    doLast {
        check(isolatedNativeRuntimeOptIn) { "Use -PsereaIsolatedNativeRuntime=true." }
        check(nativeEnabledBuildTypes == setOf("isolated")) { "Native enabled variants: $nativeEnabledBuildTypes" }
        check(nativeDisabledBuildTypes.containsAll(setOf("debug", "beta", "privateBeta", "release"))) {
            "Native disabled variants: $nativeDisabledBuildTypes"
        }
    }
}

// AGP omits dependency baseline profiles from debuggable APKs. The isolated target stays
// debuggable for its `run-as` based storage/process-death harness, so copy AGP's compiled
// variant profile into its asset set explicitly and fail if either artifact is missing.
val isolatedBaselineProfileAssetDir = layout.buildDirectory.dir("generated/isolatedBaselineProfileAssets")
val copyIsolatedBaselineProfileAssets = tasks.register<Copy>("copyIsolatedBaselineProfileAssets") {
    dependsOn("compileIsolatedArtProfile")
    val profile = layout.buildDirectory.file(
        "intermediates/binary_art_profile/isolated/compileIsolatedArtProfile/baseline.prof",
    )
    val metadata = layout.buildDirectory.file(
        "intermediates/binary_art_profile_metadata/isolated/compileIsolatedArtProfile/baseline.profm",
    )
    from(profile)
    from(metadata)
    into(isolatedBaselineProfileAssetDir.map { it.dir("dexopt") })
    doFirst {
        listOf(profile.get().asFile, metadata.get().asFile).forEach { artifact ->
            check(artifact.isFile && artifact.length() > 0L) {
                "Required isolated baseline profile artifact is missing or empty: ${artifact.path}"
            }
        }
    }
}
android.sourceSets.getByName("isolated").assets.srcDir(isolatedBaselineProfileAssetDir)
tasks.matching {
    it.name == "mergeIsolatedAssets" || it.name.contains("Isolated") &&
        (it.name.startsWith("lint") || it.name.contains("Lint"))
}.configureEach {
    dependsOn(copyIsolatedBaselineProfileAssets)
}

// Beta artifacts are intentionally unsigned. APK signing is performed only by the
// separate signing-domain CLI; no Beta packaging task receives signing credentials.
fun registerUnsignedBetaGuard(taskName: String, versionCode: Int?) = tasks.register(taskName) {
    group = "verification"
    outputs.upToDateWhen { false }
    doLast {
        if (versionCode == null || versionCode !in 2..2_100_000_000) {
            error("Beta unsigned packaging requires an explicit versionCode in 2..2100000000.")
        }
    }
}

val validatePublicBetaUnsigned = registerUnsignedBetaGuard("validatePublicBetaUnsigned", betaVersionCode)
val validatePrivateBetaUnsigned = tasks.register("validatePrivateBetaUnsigned") {
    group = "verification"
    outputs.upToDateWhen { false }
    doLast {
        val requestedPrivateVersionCode = privateVersionCodeText?.toIntOrNull()
        if (requestedPrivateVersionCode == null || requestedPrivateVersionCode !in 2..2_100_000_000) {
            error("Private Beta unsigned packaging requires -PsereaPrivateBetaVersionCode explicitly set to an integer in 2..2100000000.")
        }
    }
}
val publicBetaPackagingTasks = setOf("assembleBeta", "packageBeta", "bundleBeta")
val privateBetaPackagingTasks = setOf("assemblePrivateBeta", "packagePrivateBeta", "bundlePrivateBeta")
tasks.configureEach {
    if (name in privateBetaPackagingTasks) {
        dependsOn(validatePrivateBetaUnsigned)
    } else if (name in publicBetaPackagingTasks) {
        dependsOn(validatePublicBetaUnsigned)
    }
}

androidComponents.onVariants { variant ->
    if (variant.buildType == "beta") {
        check(variant.applicationId.get() == "app.serea.android.beta") {
            "Personal Beta applicationId drifted: expected app.serea.android.beta, got ${variant.applicationId.get()}"
        }
        betaVersionCode?.let { code ->
            variant.outputs.forEach { output ->
                output.versionCode.set(code)
            }
        }
    }
    if (variant.buildType == "privateBeta") {
        check(variant.applicationId.get() == "app.serea.android.privatebeta") {
            "Private Beta applicationId drifted: expected app.serea.android.privatebeta, got ${variant.applicationId.get()}"
        }
        variant.outputs.forEach { output ->
            output.versionCode.set(privateBetaVersionCode)
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    if (embeddedCoreOptIn) add("isolatedImplementation", "net.java.dev.jna:jna:5.17.0@aar")
    val composeBom = platform("androidx.compose:compose-bom:2025.03.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.room:room-runtime:2.7.0")
    implementation("androidx.room:room-ktx:2.7.0")
    ksp("androidx.room:room-compiler:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.12.1")
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    testImplementation("androidx.arch.core:core-testing:2.2.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("androidx.profileinstaller:profileinstaller:1.4.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    // Compose test activities must be declared in the isolated target APK so
    // ActivityScenario launches them in the app process, never in the test APK.
    add("isolatedImplementation", "androidx.compose.ui:ui-test-manifest")
}

ksp {
    // Seed historical schemas into the private build directory before a diagnostic build.
    // Actual KSP execution and schema completeness must be independently verified.
    arg("room.schemaLocation", if (offlineDiagnostic)
        layout.buildDirectory.dir("room-schemas").get().asFile.absolutePath
    else "$projectDir/schemas")
}

dependencyLocking {
    if (embeddedCoreOptIn) lockFile = file("gradle-embedded-core.lockfile")
    lockAllConfigurations()
}

// AGP 8.9's Android Test Platform configurations resolve older protobuf/Netty
// versions. Keep their test-runner transport dependencies on patched compatible
// lines; this does not add either library to the app runtime unless requested by
// a runtime dependency.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "com.google.guava" && requested.name == "guava") {
            useVersion("33.7.2-jre")
            because("CVE-2026-102554 affects Guava through 33.7.1; app lock consumers use the JVM variant")
        }
        if (requested.group == "com.google.protobuf" && requested.name in setOf(
                "protobuf-java", "protobuf-javalite", "protobuf-java-util", "protobuf-kotlin",
            )
        ) {
            useVersion("3.25.9")
            because("CVE-2024-7254 affects older protobuf releases")
        }
        if (requested.group == "io.netty") {
            useVersion("4.1.139.Final")
            because("patched 4.1 series for Android Test Platform transport dependencies")
        }
    }
}

licenseReport {
    configurations = arrayOf(
        "debugRuntimeClasspath",
        "releaseRuntimeClasspath",
        "isolatedRuntimeClasspath",
        "betaRuntimeClasspath",
        "debugUnitTestRuntimeClasspath",
        "isolatedUnitTestRuntimeClasspath",
        "isolatedAndroidTestRuntimeClasspath",
    )
}
