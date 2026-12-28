import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.ProductFlavor
import com.android.build.api.variant.FilterConfiguration
import com.google.protobuf.gradle.id
import com.mikepenz.aboutlibraries.plugin.DuplicateMode
import com.mikepenz.aboutlibraries.plugin.DuplicateRule
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Base64
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.room)
    alias(libs.plugins.protobuf)
    alias(libs.plugins.kotlin.plugin.serialization)
    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.openapi.generator)
}

val isCI = providers.environmentVariable("CI").orElse("false").map { it.toBoolean() }
// A changing diagnostic timestamp invalidates BuildConfig, KSP and Kotlin on every test run.
// Keep real build times for packaging, including combined assemble + test invocations in CI.
// Gradle also includes task options like --rerun and --tests <pattern> in taskNames.
val requestedTasks =
    gradle.startParameter.taskNames.let { args ->
        args.filterIndexed { index, arg ->
            !arg.startsWith("-") && args.getOrNull(index - 1) != "--tests"
        }
    }
val unitTestsOnly =
    requestedTasks.isNotEmpty() &&
        requestedTasks.all {
            val name = it.substringAfterLast(':')
            name == "test" || (name.startsWith("test") && name.endsWith("UnitTest"))
        }
val buildTime = if (unitTestsOnly) 0L else System.currentTimeMillis()
val shouldSign =
    isCI.zip(
        providers.environmentVariable("KEY_ALIAS").orElse("").map { it.isNotBlank() },
    ) { isCI, hasKey ->
        isCI && hasKey
    }
val ffmpegModuleExists =
    providers.provider { project.file("libs/lib-decoder-ffmpeg-release.aar").exists() }
val av1ModuleExists =
    providers.provider { project.file("libs/lib-decoder-av1-release.aar").exists() }
val mpvModuleExists =
    providers.provider { project.file("libs/wholphin-mpv-release.aar").exists() }
// Must match the check in settings.gradle.kts which registers the repository
val extensionsRepoActive =
    providers.gradleProperty("WholphinExtensionsUsername").map { it.isNotBlank() }.orElse(false)

// Release builds must bundle the native extensions (ffmpeg audio decoders, dav1d, libmpv).
// Without the ffmpeg decoder, AC3/EAC3/DTS/TrueHD audio is silent on devices that lack a
// hardware decoder, and the MPV backend does not work at all. Shipping such a build is
// almost always a mistake (missing GitHub Packages credentials on the build host).
// Opt out for a one-off with -PWholphinAllowMissingExtensions=true
val allowMissingExtensions =
    providers.gradleProperty("WholphinAllowMissingExtensions").map { it.toBoolean() }.orElse(false)
val isReleaseBuild =
    providers.provider {
        gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
    }

// See https://issuetracker.google.com/issues/402800800
val isBuildingBundle =
    providers.provider {
        gradle.startParameter.taskNames.any { it.lowercase().contains("bundle") }
    }

val gitTags =
    providers
        .exec { commandLine("git", "tag", "--list", "v*", "p*") }
        .standardOutput.asText
        .get()

val gitDescribe =
    providers
        .exec { commandLine("git", "describe", "--tags", "--long", "--match=v*") }
        .standardOutput.asText
        .getOrElse("v0.0.0")

// WeaselFin: versionCode for the shipped `weaselfin` flavor, taken from the release tag
// itself (v1.2.6 -> 10206) instead of upstream's count of the v*/p* tags in the checkout.
// That count depends on which tags a checkout happens to have. v1.2.5 was first built in
// a clone without upstream's seven p2025_* tags (they point at commits on no branch, so
// `git pull` never fetches them) and came out as 67, below v1.2.4's 73, so every TV
// refused the update with "App not installed". It was rebuilt as 74, the last release
// numbered by tag count.
// 🛑 Never go back to the tag count, and keep minor and patch below 100. Either would let
// a newer release carry a lower versionCode, and Android refuses to install those.
val weaselfinLastTagCountVersionCode = 74
val weaselfinVersionCode =
    Regex("""^v(\d+)\.(\d+)\.(\d+)-""")
        .find(gitDescribe.trim())
        ?.destructured
        ?.let { (major, minor, patch) ->
            if (minor.toInt() < 100 && patch.toInt() < 100) {
                major.toInt() * 10_000 + minor.toInt() * 100 + patch.toInt()
            } else {
                null
            }
        } ?: 1

kotlin {
    compilerOptions {
        languageVersion = org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_3
        jvmTarget = JvmTarget.JVM_11
        javaParameters = true

        // Workaround for https://github.com/google/ksp/issues/2964
        moduleName = "${project.group}_${project.name}"
    }
}

private fun Provider<String>.getInt() = get().toInt()

// User-guide capture builds (see GUIDE_CAPTURE below) are Alpha-only.
val guideCapture =
    providers
        .gradleProperty("WeaselPlexGuideCapture")
        .map { it.toBoolean() }
        .orElse(false)
        .get()
// Only register the separate, loopback-only launch target on an explicit lab build.
val localBenchmark = providers.gradleProperty("WeaselPlexLocalBenchmark").orNull == "true"
// Opt in for device performance trials. Keep routine debug iterations, package names,
// the debug signing key, and the customer release configuration unchanged.
val optimizeTrial = providers.gradleProperty("WeaselPlexOptimizeTrial").orNull == "true"
require(!optimizeTrial || !guideCapture) { "Use the regular Alpha for guide capture" }
val disabledPerfFeatures = providers.gradleProperty("WeaselPlexPerfDisabled").orNull.orEmpty()
if (disabledPerfFeatures.isNotEmpty()) {
    val known = setOf("home", "streaming", "collections", "group", "search", "navigation", "cards")
    require(localBenchmark && disabledPerfFeatures.split(",").all { it in known }) {
        "WeaselPlexPerfDisabled accepts benchmark feature names only"
    }
}
if (guideCapture &&
    gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
) {
    throw GradleException("WeaselPlexGuideCapture is only allowed for Alpha builds, never a release")
}

configure<ApplicationExtension> {
    namespace = "com.github.damontecres.wholphin"
    compileSdk = libs.versions.compileSdk.getInt()
    experimentalProperties["android.experimental.r8.dex-startup-optimization"] = true

    defaultConfig {
        applicationId = "com.github.damontecres.wholphin"
        minSdk = libs.versions.minSdk.getInt()
        targetSdk = libs.versions.targetSdk.getInt()
        versionCode = gitTags.trim().lines().size
        versionName = gitDescribe.trim().removePrefix("v").ifBlank { "0.0.0" }
        testInstrumentationRunner = "com.github.damontecres.wholphin.test.WholphinTestRunner"

        buildConfigField("long", "BUILD_TIME", buildTime.toString())

        // User-guide capture build: when true, the app never sets FLAG_SECURE, so PIN and
        // kid-profile screens can be captured on the spare capture Shield. Off unless the
        // Alpha is built with -PWeaselPlexGuideCapture=true; release builds refuse it.
        buildConfigField("boolean", "GUIDE_CAPTURE", "false")
        buildConfigField("String", "PERF_DISABLED", "\"\"")

        // WeaselFin: pinned server URL. Blank for every upstream flavor so behaviour is
        // unchanged; only the `weaselfin` flavor overrides it. Declared here so
        // BuildConfig.DEFAULT_SERVER_URL exists for all flavors and the source compiles.
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"\"")

        // WeaselFin: default home-row card height in dp. 172 is upstream's Cards.HEIGHT_2X3_DP,
        // so every upstream flavor is unchanged; only `weaselfin` overrides it. The Settings
        // slider is untouched -- this moves the DEFAULT only.
        buildConfigField("int", "DEFAULT_CARD_HEIGHT_DP", "172")

        // WeaselFin: preferred builtin order by NavDrawerItem id. Libraries keep UserViews
        // order. Empty for upstream flavors, preserving their existing behavior.
        // Only applies where the user has not pinned/reordered anything themselves.
        buildConfigField("String", "DEFAULT_NAV_ORDER", "\"\"")

        // WeaselFin: which GitHub repo the in-app updater checks. Upstream's value here, so
        // every upstream flavor behaves exactly as before; only the `weaselfin` flavor
        // overrides it.
        //
        // 🛑 A fork MUST override this. Android refuses to install an update whose signing
        // key differs from the installed app, so pointing a fork's updater at upstream
        // offers users a download that can never install.
        buildConfigField("String", "UPDATE_REPO", "\"damontecres/Wholphin\"")

        // WeaselFin: pinned Seerr URL. Blank for every upstream flavor, so the Seerr
        // setup flow is completely unchanged for them; only `weaselfin` overrides it.
        buildConfigField("String", "DEFAULT_SEERR_URL", "\"\"")

        // WeaselFin: which AppThemeColors value a fresh install starts on. Upstream
        // flavors keep PURPLE, so their default is unchanged.
        buildConfigField("String", "DEFAULT_THEME", "\"PURPLE\"")

        // WeaselPlex defaults to forced translations; upstream flavors inherit the server.
        buildConfigField("String", "DEFAULT_SUBTITLE_MODE", "\"USE_USER_PROFILE\"")

        // WeaselFin: base name of the release asset the updater looks for, and of the
        // downloaded APK. Upstream's own name here so every upstream flavor is unchanged.
        buildConfigField("String", "UPDATE_ASSET_NAME", "\"Wholphin\"")

        // WeaselFin: where a phone can approve this TV's Quick Connect code ("Sign in with
        // theweasel.tv"). Blank for every upstream flavor, which keeps the plain code dialog;
        // only `weaselfin` overrides it, and the dialog shows a QR code when it is set.
        buildConfigField("String", "QUICK_CONNECT_APPROVE_URL", "\"\"")
        // The short address shown next to the QR code for typing it by hand.
        buildConfigField("String", "QUICK_CONNECT_APPROVE_LABEL", "\"\"")

        // WeaselPlex kid profiles (runbooks/kid-profiles): the session gate, kid protection, the
        // always-show-the-profile-screen rule and the website's kid routes. Off, with no website,
        // for every upstream flavor; only `weaselfin` turns them on.
        buildConfigField("boolean", "KID_PROFILES_ENABLED", "false")
        buildConfigField("String", "WEASELPLEX_WEBSITE_URL", "\"\"")
    }

    signingConfigs {
        if (shouldSign.get()) {
            create("ci") {
                file("ci.keystore").writeBytes(
                    Base64.getDecoder().decode(System.getenv("SIGNING_KEY")),
                )
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                storePassword = System.getenv("KEY_STORE_PASSWORD")
                storeFile = file("ci.keystore")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }

        // WeaselFin: local release signing.
        //
        // 🛑 Credentials are read from local.properties, which is gitignored. They are
        // never hardcoded and never placed in a tracked file: this fork's GitHub repo is
        // PUBLIC, so a keystore or passphrase committed here would be compromised
        // permanently and the signing identity would have to be abandoned — which would
        // break updates for every installed device.
        //
        // Activated by `release.signing.config=weaselfin` in local.properties, which is
        // upstream's own hook (see buildTypes.release below). This block is skipped
        // entirely on any machine that has not set it up, so upstream builds and CI are
        // unaffected.
        val weaselfinProps = project.rootProject.file("local.properties")
        if (weaselfinProps.exists()) {
            val props = Properties().apply { weaselfinProps.inputStream().use { load(it) } }
            val storePath = props["weaselfin.storeFile"]?.toString()
            if (!storePath.isNullOrBlank()) {
                create("weaselfin") {
                    storeFile = file(storePath)
                    storePassword = props["weaselfin.storePassword"]?.toString()
                    keyAlias = props["weaselfin.keyAlias"]?.toString()
                    keyPassword = props["weaselfin.keyPassword"]?.toString()
                    enableV1Signing = true
                    enableV2Signing = true
                    enableV3Signing = true
                    enableV4Signing = true
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            isDebuggable = false
            if (shouldSign.get()) {
                signingConfig = signingConfigs.getByName("ci")
            } else {
                val localPropertiesFile = project.rootProject.file("local.properties")
                if (localPropertiesFile.exists()) {
                    val properties = Properties()
                    properties.load(localPropertiesFile.inputStream())
                    val signingConfigName = properties["release.signing.config"]?.toString()
                    if (signingConfigName != null) {
                        signingConfig = signingConfigs.getByName(signingConfigName)
                    }
                }
            }
        }

        debug {
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = true
            applicationIdSuffix = ".debug"
        }

        // On-device development without publishing a customer update. Keep the
        // WeaselPlex flavor's resources/defaults, but use a separate install and
        // the host's debug key. Skip R8/resource shrinking for quick iterations.
        create("alpha") {
            initWith(getByName("debug"))
            if (optimizeTrial) {
                isDebuggable = false
                isMinifyEnabled = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "performance-rules.pro")
            }
            applicationIdSuffix = ".alpha"
            versionNameSuffix = "-alpha"
            matchingFallbacks += "debug"
            buildConfigField("boolean", "UPDATING_ENABLED", "false")
            buildConfigField("boolean", "GUIDE_CAPTURE", guideCapture.toString())
        }
        if (localBenchmark) {
            create("benchmark") {
                initWith(getByName("debug"))
                if (optimizeTrial) {
                    isDebuggable = false
                    isMinifyEnabled = true
                    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "performance-rules.pro")
                }
                applicationIdSuffix = ".benchmark"
                buildConfigField("String", "PERF_DISABLED", "\"$disabledPerfFeatures\"")
                versionNameSuffix = "-benchmark"
                matchingFallbacks += "debug"
                buildConfigField("boolean", "UPDATING_ENABLED", "false")
                buildConfigField("String", "DEFAULT_SERVER_URL", "\"http://127.0.0.1:18196\"")
                buildConfigField("String", "DEFAULT_SEERR_URL", "\"http://127.0.0.1:18555\"")
                buildConfigField("String", "WEASELPLEX_WEBSITE_URL", "\"\"")
                buildConfigField("String", "QUICK_CONNECT_APPROVE_URL", "\"http://127.0.0.1:18196/connect\"")
                buildConfigField("String", "QUICK_CONNECT_APPROVE_LABEL", "\"Benchmark only\"")
            }
        }
    }
    flavorDimensions += "version"
    productFlavors {
        val featureLeanback = "leanback"
        val featureUpdate = "UPDATING_ENABLED"
        val featureDiscover = "DISCOVER_ENABLED"
        val featureCoachMarks = "COACH_MARK_TOUR_ENABLED"

        fun ProductFlavor.setFeatureFlag(
            name: String,
            enabled: Boolean,
        ) {
            this.buildConfigField("boolean", name, "Boolean.parseBoolean(\"${enabled}\")")
        }
        create("default") {
            dimension = "version"
            isDefault = true
            manifestPlaceholders += mapOf(featureLeanback to false)
            setFeatureFlag(featureUpdate, true)
            setFeatureFlag(featureDiscover, true)
            setFeatureFlag(featureCoachMarks, false)
        }
        // WeaselPlex (DaCrib) — mirrors `default` exactly, which is the only flavor with
        // DISCOVER_ENABLED (the Seerr integration), plus the pinned server URL.
        // Do NOT base this on `firetv`: that ships with Seerr disabled.
        //
        // The FLAVOR stays named `weaselfin` deliberately. Renaming it would rename the
        // source dir, the signing-config key, every local.properties key and every Gradle
        // task -- a large noisy diff for zero user-visible gain. Nothing a user sees comes
        // from the flavor name.
        create("weaselfin") {
            dimension = "version"
            buildConfigField("int", "DEFAULT_CARD_HEIGHT_DP", "170")
            // Install identity for the shipped build. Scoped to THIS flavor only:
            // `default`, `appstore` and `firetv` inherit defaultConfig's upstream id and are
            // untouched. Only applicationId is changed -- the Kotlin `namespace` above stays
            // upstream's, because namespace is internal (it only decides where BuildConfig/R
            // are generated) while applicationId alone controls install identity.
            // D-33: tv.theweasel.player -> tv.theweasel.weaselfin.
            // R1 (2026-08-25): -> tv.theweasel.weaselplex for the WeaselPlex rename.
            // 🛑 An applicationId change means existing installs CANNOT update in place --
            // the new build installs ALONGSIDE the old one. Every installed device needs a
            // one-time uninstall + reinstall. See runbooks/weaselfin-app-id-change.md.
            // Done now because it costs 2 devices today and ~50 after Phase 5 begins.
            applicationId = "tv.theweasel.weaselplex"
            versionCode = weaselfinVersionCode
            manifestPlaceholders += mapOf(featureLeanback to false)
            setFeatureFlag(featureUpdate, true)
            setFeatureFlag(featureDiscover, true)
            setFeatureFlag(featureCoachMarks, true)
            buildConfigField("String", "DEFAULT_SERVER_URL", "\"https://media.theweasel.tv\"")
            buildConfigField("String", "UPDATE_REPO", "\"Weaseltv/Wholphin\"")
            buildConfigField("String", "DEFAULT_SEERR_URL", "\"https://requests.theweasel.tv\"")
            buildConfigField(
                "String",
                "QUICK_CONNECT_APPROVE_URL",
                "\"https://theweasel.tv/weaselplex/connect\"",
            )
            buildConfigField("String", "QUICK_CONNECT_APPROVE_LABEL", "\"theweasel.tv/plex\"")
            buildConfigField("boolean", "KID_PROFILES_ENABLED", "true")
            buildConfigField("String", "WEASELPLEX_WEBSITE_URL", "\"https://theweasel.tv\"")
            buildConfigField("String", "DEFAULT_THEME", "\"WEASELTV\"")
            buildConfigField("String", "DEFAULT_SUBTITLE_MODE", "\"ONLY_FORCED\"")
            // 🛑 Deliberately still "WeaselFin" (ruling R5, 2026-08-25). The in-app updater
            // matches the GitHub release asset by FILENAME, so renaming this and the assets
            // together would mean shipping both names in the transition release, as
            // v1.0.6-18 had to. Not worth it: the asset name is invisible to users.
            buildConfigField("String", "UPDATE_ASSET_NAME", "\"WeaselFin\"")
            buildConfigField(
                "String",
                "DEFAULT_NAV_ORDER",
                "\"a_favorites,a_discover,Collections,Movies,TV Shows,Stand Up Comedy,Sports\"",
            )
        }
        create("appstore") {
            dimension = "version"
            manifestPlaceholders += mapOf(featureLeanback to true)
            setFeatureFlag(featureUpdate, false)
            setFeatureFlag(featureDiscover, true)
            setFeatureFlag(featureCoachMarks, false)
        }
        create("firetv") {
            dimension = "version"
            manifestPlaceholders += mapOf(featureLeanback to true)
            setFeatureFlag(featureUpdate, false)
            setFeatureFlag(featureDiscover, false)
            setFeatureFlag(featureCoachMarks, false)
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        buildConfig = true
    }

    splits {
        abi {
            // Disable split abis when building bundles
            isEnable = !isBuildingBundle.get()

            reset()
            val targetAbi = providers.gradleProperty("WeaselPlexTargetAbi").orNull
            val supportedAbis = listOf("armeabi-v7a", "arm64-v8a", "x86_64")
            require(targetAbi == null || targetAbi in supportedAbis) {
                "WeaselPlexTargetAbi must be one of $supportedAbis"
            }
            include(*(targetAbi?.let { listOf(it) } ?: supportedAbis).toTypedArray())
            isUniversalApk = targetAbi == null
        }
    }
    packaging {
        jniLibs {
            // Work around because libass-android & wholphin-mpv both (incorrectly) package libc++_shared.so
            pickFirsts += "lib/*/libc++_shared.so"
        }
    }

    sourceSets {
        getByName("main") {
            kotlin.directories += "$buildDir/generated/seerr_api/src/main/kotlin"
        }
        getByName("test") {
            resources.srcDir("schemas")
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "2048m"
                // Amortize Robolectric startup, but still recycle the worker to bound its memory.
                it.forkEvery = 100L
                // Tier 1 defaults to a 48 MiB code cache. A full worker exhausts it on JDK 21.
                it.jvmArgs("-XX:MaxMetaspaceSize=512m", "-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=128m")
                val unitTmp =
                    layout.buildDirectory
                        .dir("tmp/unit-tests")
                        .get()
                        .asFile
                unitTmp.mkdirs()
                it.systemProperty("java.io.tmpdir", unitTmp.absolutePath)
                it.testLogging {
                    exceptionFormat = TestExceptionFormat.FULL
                    showCauses = true
                    showStackTraces = true
                    events("failed")
                }
            }
        }
    }

    lint {
        disable.add("MissingTranslation")
    }
    androidResources {
        generateLocaleConfig = true
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("benchmark")) { variant ->
        variant.enable = variant.productFlavors.any { it.second == "weaselfin" }
    }
    beforeVariants(selector().withBuildType("alpha")) { variant ->
        // Alpha is a WeaselPlex workflow; don't add upstream Alpha variants.
        variant.enable = variant.productFlavors.any { it.second == "weaselfin" }
    }
    onVariants(selector().all()) { variant ->
        if (variant.buildType == "alpha") {
            // Epoch 2 contains the accepted requests + episode-range baseline.
            // Android rejects older epoch-1 branches instead of silently dropping
            // those features. Same-epoch Alpha tweaks still reinstall in place.
            variant.outputs.forEach { it.versionCode.set(2) }
        }
        variant.outputs
            .map { it as com.android.build.api.variant.impl.VariantOutputImpl }
            .forEach { output ->
                val abi =
                    output
                        .getFilter(FilterConfiguration.FilterType.ABI)
                        .let { if (it != null) "-${it.identifier}" else "" }
                val outputFileName =
                    "Wholphin-${variant.flavorName}-${variant.buildType}-${output.versionName.get()}-${output.versionCode.get()}$abi.apk"
                output.outputFileName = outputFileName
            }
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.protobuf.kotlin.lite.get().version}"
    }
    generateProtoTasks {
        all().forEach {
            it.plugins {
                id("java") {
                    option("lite")
                }
            }
            it.builtins {
                id("kotlin") {
                    option("lite")
                }
            }
        }
    }
}
aboutLibraries {
    collect {
        configPath = file("config")
    }
    library {
        duplicationMode = DuplicateMode.MERGE
        duplicationRule = DuplicateRule.SIMPLE
    }
}

openApiGenerate {
    generatorName.set("kotlin")
    inputSpec.set("$projectDir/src/main/seerr/seerr-api.yml")
    templateDir.set("$projectDir/src/main/seerr/templates")
    outputDir.set("$buildDir/generated/seerr_api")
    apiPackage.set("com.github.damontecres.wholphin.api.seerr")
    modelPackage.set("com.github.damontecres.wholphin.api.seerr.model")
    groupId.set("com.github.damontecres.wholphin.api.seerr")
    id.set("seerr-api")
    packageName.set("com.github.damontecres.wholphin.api.seerr")
    additionalProperties.apply {
        put("serializationLibrary", "kotlinx_serialization")
        put("sortModelPropertiesByRequiredFlag", true)
        put("sortParamsByRequiredFlag", true)
        put("useCoroutines", true)
        put("enumPropertyNaming", "UPPERCASE")
        put("modelMutable", false)

        // Note: this is only for downloading files, so it's not necessary to enable
        put("supportAndroidApiLevel25AndBelow", false)
    }
}

tasks.named("preBuild") {
    dependsOn.add(tasks.named("openApiGenerate"))
}

// WeaselFin: refuse to build a shipped APK that can't install over the last release, e.g.
// when the release was tagged `v1.3` instead of `v1.3.0` and the code falls back to 1.
tasks.matching { it.name == "preWeaselfinReleaseBuild" }.configureEach {
    doFirst {
        if (weaselfinVersionCode <= weaselfinLastTagCountVersionCode) {
            throw GradleException(
                "WeaselPlex versionCode $weaselfinVersionCode is not above " +
                    "$weaselfinLastTagCountVersionCode (git describe: '${gitDescribe.trim()}'). " +
                    "Tag the release commit vX.Y.Z and build from that tag.",
            )
        }
    }
}

// An Alpha playback test must exercise the real decoder/MPV libraries too.
// Unlike the release guard, this requires no release tag or production key.
tasks.matching { it.name == "preWeaselfinAlphaBuild" }.configureEach {
    doFirst {
        if (!extensionsRepoActive.get() &&
            !(ffmpegModuleExists.get() && av1ModuleExists.get() && mpvModuleExists.get())
        ) {
            throw GradleException(
                "WeaselPlex Alpha requires ffmpeg, AV1 and MPV extensions. " +
                    "Configure WholphinExtensionsUsername/WholphinExtensionsPassword in " +
                    "~/.gradle/gradle.properties or provide all three AARs in app/libs.",
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    // No-Compose UI (2026-11-22): Leanback / RecyclerView / Views, Settings on Leanback Preference
    implementation(libs.androidx.leanback)
    implementation(libs.androidx.leanback.grid)
    implementation(libs.androidx.leanback.preference)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.coil.view)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.protobuf.kotlin.lite)
    implementation(libs.androidx.tvprovider)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.ui)
    implementation(libs.ass.media)

    implementation(libs.coil.core)
    implementation(libs.coil.network.cachecontrol)
    implementation(libs.coil.network.okhttp)
    implementation(libs.coil.gif)
    implementation(libs.coil.svg)

    implementation(libs.jellyfin.core)
    implementation(libs.jellyfin.api)
    implementation(libs.jellyfin.api.okhttp)

    // QR code for "Sign in with theweasel.tv" in the Quick Connect dialog (pure Java).
    implementation(libs.zxing.core)

    implementation(libs.kotlinx.serialization.core)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.hilt.android)
    implementation(libs.androidx.room.common.jvm)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.palette.ktx)
    implementation(libs.androidx.media3.effect)
    ksp(libs.androidx.room.compiler)
    ksp(libs.hilt.android.compiler)
    ksp(libs.androidx.hilt.compiler)

    implementation(libs.timber)
    implementation(libs.slf4j2.timber)
    implementation(libs.aboutlibraries.core)
    implementation(libs.acra.http)
    implementation(libs.acra.dialog)
    implementation(libs.acra.limiter)
    compileOnly(libs.auto.service.annotations)
    ksp(libs.auto.service.ksp)
    implementation(platform(libs.okhttp.bom))
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.kache)
    implementation(libs.kache.file)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    if (ffmpegModuleExists.get()) {
        logger.info("Using local ffmpeg decoder")
        implementation(files("libs/lib-decoder-ffmpeg-release.aar"))
    } else if (extensionsRepoActive.get()) {
        logger.info("Using prebuilt ffmpeg decoder")
        implementation(libs.wholphin.extensions.ffmpeg)
    } else if (isReleaseBuild.get() && !allowMissingExtensions.get()) {
        throw GradleException(
            "Media3 ffmpeg decoder was NOT found. Release builds require the Wholphin extensions: " +
                "set WholphinExtensionsUsername/WholphinExtensionsPassword in ~/.gradle/gradle.properties " +
                "or place lib-decoder-ffmpeg-release.aar in app/libs. " +
                "Override with -PWholphinAllowMissingExtensions=true",
        )
    } else {
        logger.warn("Media3 ffmpeg decoder was NOT found")
    }
    if (av1ModuleExists.get()) {
        logger.info("Using local av1 decoder")
        implementation(files("libs/lib-decoder-av1-release.aar"))
    } else if (extensionsRepoActive.get()) {
        logger.info("Using prebuilt av1 decoder")
        implementation(libs.wholphin.extensions.av1)
    } else {
        logger.warn("Media3 av1 decoder was NOT found")
    }
    if (mpvModuleExists.get()) {
        logger.info("Using local libMPV build")
        implementation(files("libs/wholphin-mpv-release.aar"))
    } else if (extensionsRepoActive.get()) {
        logger.info("Using prebuilt libMPV")
        implementation(libs.wholphin.extensions.mpv)
    } else {
        logger.warn("libMPV was NOT found, using stub library")
        implementation(project(":wholphin-mpv-stub"))
    }

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.core.testing)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.runner)
    androidTestImplementation(libs.hilt.android.testing)
}
