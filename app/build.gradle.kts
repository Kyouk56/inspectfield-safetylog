import java.net.URI
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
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

// Precedence for every configurable value: CLI -P > environment variable > gradle.properties.
// Environment variables must win over the committed gradle.properties defaults so CI can
// inject its own signing keystore and build configuration.
fun configValue(name: String): String? =
    (project.gradle.startParameter.projectProperties[name] as? String)
        ?: System.getenv(name)
        ?: (project.findProperty(name) as? String)

fun signingSecret(name: String): String? =
    configValue(name) ?: signingSecrets.getProperty(name)

// Google's public AdMob test IDs. Debug builds fall back to them; release builds must not.
val googleTestAdMobAppId = "ca-app-pub-3940256099942544~3347511713"
val googleTestAdMobBannerId = "ca-app-pub-3940256099942544/6300978111"

val admobAppId = configValue("SAFETYLOG_ADMOB_APP_ID") ?: googleTestAdMobAppId
val admobBannerId = configValue("SAFETYLOG_ADMOB_BANNER_ID") ?: googleTestAdMobBannerId
val apiBaseUrl = configValue("AUTH_API_BASE_URL") ?: ""
val authPublicKey = configValue("AUTH_PUBLIC_KEY_SPKI_BASE64") ?: ""

// Release keystore path: configured value (CLI / env / gradle.properties), else the
// legacy app/keystore default if a keystore happens to exist there.
val releaseKeystoreFile: File? = run {
    val configured = configValue("SAFETYLOG_KEYSTORE_FILE")
    when {
        !configured.isNullOrBlank() -> file(configured)
        else -> file("keystore/safetylog-release.jks").takeIf { it.exists() }
    }
}
val releaseKeystorePassword = signingSecret("SAFETYLOG_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingSecret("SAFETYLOG_KEY_ALIAS")
val releaseKeyPassword = signingSecret("SAFETYLOG_KEY_PASSWORD")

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
        versionCode = 26
        versionName = "1.0.23"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        manifestPlaceholders["admobAppId"] = admobAppId
        buildConfigField("String", "ADMOB_BANNER_ID", "\"$admobBannerId\"")

        // Developer/test controls (sandbox auth, role & paid-tier simulation) are
        // opt-in for local debug testing via -PenableTestControls=true or
        // SAFETYLOG_ENABLE_TEST_CONTROLS=true (CLI -P wins over env). Both the default debug
        // build and every release build run the production behavior (controls off).
        val enableTestControls = (project.gradle.startParameter.projectProperties["enableTestControls"] as? String)?.toBoolean()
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
            // A release build must never fall back to the public debug signing key.
            // Leaving storeFile null makes AGP fail the release build with a clear error;
            // debug builds are unaffected because they use their own signing config.
            storeFile = releaseKeystoreFile?.takeIf { it.exists() }
            storePassword = releaseKeystorePassword.orEmpty()
            keyAlias = releaseKeyAlias ?: "safetylog_release"
            keyPassword = releaseKeyPassword.orEmpty()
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

// Release builds must ship real production configuration: a missing or unreadable signing
// keystore, blank signing credentials, an invalid server URL / RSA public key, or invalid or
// test AdMob IDs would silently produce a non-functional, unsigned or policy-violating
// release. All problems are collected and reported together. Debug builds keep the fallbacks
// above so local development still works.

// Returns a description of the problem, or null when the value is a usable https base URL.
fun releaseBaseUrlProblem(raw: String): String? {
    val uri = try {
        URI(raw)
    } catch (e: Exception) {
        return "AUTH_API_BASE_URL is not a valid URL: ${e.message}"
    }
    return when {
        !uri.scheme.equals("https", ignoreCase = true) -> "AUTH_API_BASE_URL must be an https:// URL."
        uri.host.isNullOrBlank() -> "AUTH_API_BASE_URL must include a valid host."
        uri.userInfo != null -> "AUTH_API_BASE_URL must not include user information."
        uri.fragment != null -> "AUTH_API_BASE_URL must not include a fragment."
        else -> null
    }
}

// Returns a description of the problem, or null when the value is a Base64 X.509 SPKI RSA
// public key of at least 2048 bits (the format the app verifies snapshot JWTs with).
fun releasePublicKeyProblem(raw: String): String? {
    val der = try {
        Base64.getDecoder().decode(raw.trim())
    } catch (e: IllegalArgumentException) {
        return "AUTH_PUBLIC_KEY_SPKI_BASE64 is not valid Base64."
    }
    val key = try {
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) as? RSAPublicKey
    } catch (e: Exception) {
        return "AUTH_PUBLIC_KEY_SPKI_BASE64 is not a valid X.509 SPKI RSA public key: ${e.message}"
    }
    if (key == null) return "AUTH_PUBLIC_KEY_SPKI_BASE64 is not an RSA public key."
    val bits = key.modulus.bitLength()
    if (bits < 2048) return "AUTH_PUBLIC_KEY_SPKI_BASE64 RSA key is $bits bits; at least 2048 bits is required."
    return null
}

val googleTestAdMobPublisherId = "ca-app-pub-3940256099942544"
val zeroAdMobPublisherId = "ca-app-pub-0000000000000000"

// Returns a description of the problem, or null when the value looks like a real AdMob ID
// of the right shape ("ca-app-pub-<16 digits><separator><digits>") and is not a test ID.
fun releaseAdMobIdProblem(raw: String?, name: String, separator: String, googleTestId: String): String? {
    val value = raw.orEmpty().trim()
    if (value.isEmpty()) return "$name is blank."
    if (value == googleTestId) return "$name is still Google's test ID ($googleTestId)."
    val pattern = Regex("^ca-app-pub-\\d{16}${Regex.escape(separator)}\\d+")
    if (!pattern.matches(value)) {
        return "$name ('$value') is not a valid AdMob ID (expected ca-app-pub-<16 digits>$separator<digits>)."
    }
    val publisher = value.substringBefore(separator)
    if (publisher == googleTestAdMobPublisherId) return "$name uses Google's test publisher ID ($publisher)."
    if (publisher == zeroAdMobPublisherId) return "$name uses an all-zero publisher ID ($publisher)."
    return null
}

val validateReleaseConfig = tasks.register("validateReleaseConfig") {
    group = "verification"
    description = "Fails release packaging when signing, auth or ad configuration is missing, invalid or still the Google test IDs."
    val apiBase = apiBaseUrl
    val authKey = authPublicKey
    val appId = admobAppId
    val bannerId = admobBannerId
    val keystore = releaseKeystoreFile
    val keystorePass = releaseKeystorePassword
    val keyAliasValue = releaseKeyAlias
    val keyPass = releaseKeyPassword
    doLast {
        val problems = buildList {
            if (keystore == null) {
                add("SAFETYLOG_KEYSTORE_FILE is not set and no default app keystore exists (set the Gradle property, env var or signing-secrets.properties).")
            } else if (!keystore.isFile || !keystore.canRead()) {
                add("Release keystore is missing or unreadable: ${keystore.path}")
            }
            if (keystorePass.isNullOrBlank()) {
                add("SAFETYLOG_KEYSTORE_PASSWORD is blank (set the Gradle property, env var or signing-secrets.properties).")
            }
            if (keyAliasValue.isNullOrBlank()) add("SAFETYLOG_KEY_ALIAS is blank.")
            if (keyPass.isNullOrBlank()) {
                add("SAFETYLOG_KEY_PASSWORD is blank (set the Gradle property, env var or signing-secrets.properties).")
            }
            if (apiBase.isBlank()) {
                add("AUTH_API_BASE_URL is blank (set the Gradle property or env var).")
            } else {
                releaseBaseUrlProblem(apiBase)?.let { add(it) }
            }
            if (authKey.isBlank()) {
                add("AUTH_PUBLIC_KEY_SPKI_BASE64 is blank (set the Gradle property or env var).")
            } else {
                releasePublicKeyProblem(authKey)?.let { add(it) }
            }
            releaseAdMobIdProblem(appId, "SAFETYLOG_ADMOB_APP_ID", "~", googleTestAdMobAppId)?.let { add(it) }
            releaseAdMobIdProblem(bannerId, "SAFETYLOG_ADMOB_BANNER_ID", "/", googleTestAdMobBannerId)?.let { add(it) }
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Release configuration is incomplete:\n - " + problems.joinToString("\n - "))
        }
    }
}

// Gate every release packaging/signing entry point (APK, AAB and AGP's package/sign tasks),
// including flavor variants such as assembleProdRelease, on the config validation.
tasks.matching { task ->
    val name = task.name
    name == "packageRelease" ||
        name == "packageReleaseBundle" ||
        name == "signReleaseBundle" ||
        (name.startsWith("assemble") && name.endsWith("Release")) ||
        (name.startsWith("bundle") && name.endsWith("Release"))
}.configureEach {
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
