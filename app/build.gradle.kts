import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Release signing secrets are read from a gitignored local file, then from Gradle
// properties / environment (CI). Never hardcode or commit them.
val signingSecrets = Properties().apply {
    val secretsFile = rootProject.file("signing-secrets.properties")
    if (secretsFile.exists()) secretsFile.inputStream().use { load(it) }
}
fun signingSecret(name: String): String? =
    project.findProperty(name) as? String
        ?: System.getenv(name)
        ?: signingSecrets.getProperty(name)

fun buildProperty(name: String): String? =
    project.findProperty(name) as? String ?: System.getenv(name)

// Google's public AdMob test IDs. Debug builds fall back to them; release builds must not.
val googleTestAdMobAppId = "ca-app-pub-3940256099942544~3347511713"
val googleTestAdMobBannerId = "ca-app-pub-3940256099942544/6300978111"

val admobAppId = buildProperty("SAFETYLOG_ADMOB_APP_ID") ?: googleTestAdMobAppId
val admobBannerId = buildProperty("SAFETYLOG_ADMOB_BANNER_ID") ?: googleTestAdMobBannerId
val apiBaseUrl = buildProperty("AUTH_API_BASE_URL") ?: ""
val authPublicKey = buildProperty("AUTH_PUBLIC_KEY_SPKI_BASE64") ?: ""

android {
    namespace = "com.safetylog.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.safetylog.inspection.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 24
        versionName = "1.0.21"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        manifestPlaceholders["admobAppId"] = admobAppId
        buildConfigField("String", "ADMOB_BANNER_ID", "\"$admobBannerId\"")

        // Developer/test controls (sandbox auth, role & paid-tier simulation) are
        // opt-in for local debug testing via -PenableTestControls=true or
        // SAFETYLOG_ENABLE_TEST_CONTROLS=true. Both the default debug build and every
        // release build run the production behavior (controls off).
        val enableTestControls = (project.findProperty("enableTestControls") as? String)?.toBoolean()
            ?: (System.getenv("SAFETYLOG_ENABLE_TEST_CONTROLS")?.toBoolean() ?: false)
        buildConfigField("Boolean", "ENABLE_TEST_CONTROLS", enableTestControls.toString())

        // Server-authoritative authorization. Release builds must supply both values;
        // without them privileged actions fail closed (inspections remain fully offline).
        buildConfigField("String", "AUTH_API_BASE_URL", "\"$apiBaseUrl\"")
        buildConfigField("String", "AUTH_PUBLIC_KEY_SPKI_BASE64", "\"$authPublicKey\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        create("release") {
            val defaultKeystore = file("keystore/safetylog-release.jks")
            val keystorePath = project.findProperty("SAFETYLOG_KEYSTORE_FILE") as? String
                ?: System.getenv("SAFETYLOG_KEYSTORE_FILE")
                ?: if (defaultKeystore.exists()) defaultKeystore.absolutePath else null
            val keystorePass = signingSecret("SAFETYLOG_KEYSTORE_PASSWORD")
            val keyAliasStr = signingSecret("SAFETYLOG_KEY_ALIAS") ?: "safetylog_release"
            val keyPassStr = signingSecret("SAFETYLOG_KEY_PASSWORD")

            // A release build must never fall back to the public debug signing key.
            // Leaving storeFile null makes AGP fail the release build with a clear error;
            // debug builds are unaffected because they use their own signing config.
            storeFile = keystorePath?.let(::file)?.takeIf { it.exists() }
            storePassword = keystorePass.orEmpty()
            keyAlias = keyAliasStr
            keyPassword = keyPassStr.orEmpty()
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
            // A release build can never enable test controls, even if the property is passed.
            buildConfigField("Boolean", "ENABLE_TEST_CONTROLS", "false")
            ndk {
                debugSymbolLevel = "FULL"
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Room schema export for migration validation (D-20).
ksp {
    arg("room.schemaLocation", "${project.projectDir}/schemas")
}

// Release builds must ship real production configuration: a missing auth server or
// Google's AdMob test IDs would silently produce a non-functional or policy-violating
// release. Debug builds keep the fallbacks above so local development still works.
val validateReleaseConfig = tasks.register("validateReleaseConfig") {
    group = "verification"
    description = "Fails release packaging when production auth/ad configuration is missing or still the Google test IDs."
    val apiBase = apiBaseUrl
    val authKey = authPublicKey
    val appId = admobAppId
    val bannerId = admobBannerId
    doLast {
        val problems = buildList {
            if (apiBase.isBlank()) add("AUTH_API_BASE_URL is blank (set the Gradle property or env var).")
            if (authKey.isBlank()) add("AUTH_PUBLIC_KEY_SPKI_BASE64 is blank (set the Gradle property or env var).")
            if (appId.isBlank()) {
                add("SAFETYLOG_ADMOB_APP_ID is blank.")
            } else if (appId == googleTestAdMobAppId) {
                add("SAFETYLOG_ADMOB_APP_ID is still Google's test ID ($googleTestAdMobAppId).")
            }
            if (bannerId.isBlank()) {
                add("SAFETYLOG_ADMOB_BANNER_ID is blank.")
            } else if (bannerId == googleTestAdMobBannerId) {
                add("SAFETYLOG_ADMOB_BANNER_ID is still Google's test ID ($googleTestAdMobBannerId).")
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Release configuration is incomplete:\n - " + problems.joinToString("\n - "))
        }
    }
}

tasks.matching { it.name == "assembleRelease" || it.name == "bundleRelease" }.configureEach {
    dependsOn(validateReleaseConfig)
}

dependencies {
    // Compose & Material 3 (versions managed by the Compose BOM)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // Room Database
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Image Loading
    implementation(libs.coil.compose)

    // In-App Purchases
    implementation(libs.androidx.billing.ktx)

    // Android Core & File Handling
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.documentfile)

    // Google Credential Manager & OAuth Identity
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.googleid)

    // Google Mobile Ads (AdMob) & Multi-Network Mediation Adapters (100% Free Developer SDKs)
    implementation(libs.play.services.ads)
    implementation(libs.mediation.facebook)
    implementation(libs.mediation.unity)

    // Unit Testing
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.kotlinx.coroutines.test)
}
