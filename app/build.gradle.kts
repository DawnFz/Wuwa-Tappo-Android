import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

// Local test builds get a timestamped versionName (unless -PwtaReleaseVersion=...
// is passed). versionCode uses YYMMDDNN (e.g. 26122501 for 2026-12-25 build #01)
// controlled by -PwtaBuildSeq (1..99, default 1), or overridden via -PwtaVersionCode.
val wtaBuildStamp = providers.gradleProperty("wtaBuildStamp").orNull
    ?: LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
val wtaReleaseVersion = providers.gradleProperty("wtaReleaseVersion").orNull?.trim()?.takeIf { it.isNotEmpty() }
val wtaVersionName = wtaReleaseVersion ?: "0.2.0-test.$wtaBuildStamp"
val wtaBuildTime = runCatching {
    LocalDateTime.parse(wtaBuildStamp, DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
}.getOrNull() ?: LocalDateTime.now()
val wtaBuildSeq = providers.gradleProperty("wtaBuildSeq").orNull?.trim()?.toIntOrNull() ?: 1
require(wtaBuildSeq in 1..99) { "wtaBuildSeq must be between 1 and 99 (got $wtaBuildSeq)" }
val wtaVersionCode = providers.gradleProperty("wtaVersionCode").orNull?.toIntOrNull() ?: (
    ((wtaBuildTime.year % 100) * 10_000 + wtaBuildTime.monthValue * 100 + wtaBuildTime.dayOfMonth) * 100 + wtaBuildSeq
    )

// Local shrinker smoke tests can coexist with this machine's Debug install.
val localRelease = providers.gradleProperty("wtaLocalRelease").orNull == "true"
val unsignedRelease = providers.gradleProperty("wtaUnsignedRelease").orNull == "true"

val keystorePropertiesFile = rootProject.file("keystore.properties")
val releaseSigningProps: Map<String, String>? = when {
    keystorePropertiesFile.isFile -> Properties().apply {
        keystorePropertiesFile.inputStream().use(::load)
    }.let { props ->
        mapOf(
            "storeFile" to props.getProperty("storeFile").orEmpty().trim(),
            "storePassword" to props.getProperty("storePassword").orEmpty(),
            "keyAlias" to props.getProperty("keyAlias").orEmpty().trim(),
            "keyPassword" to props.getProperty("keyPassword").orEmpty(),
        )
    }
    !System.getenv("WTA_KEYSTORE_FILE").isNullOrBlank() -> mapOf(
        "storeFile" to System.getenv("WTA_KEYSTORE_FILE").orEmpty().trim(),
        "storePassword" to System.getenv("WTA_KEYSTORE_PASSWORD").orEmpty(),
        "keyAlias" to System.getenv("WTA_KEY_ALIAS").orEmpty().trim(),
        "keyPassword" to System.getenv("WTA_KEY_PASSWORD").orEmpty(),
    )
    else -> null
}

val useReleaseSigning = !localRelease && !unsignedRelease && releaseSigningProps != null
val releaseStoreFile: File? = if (useReleaseSigning) {
    val props = checkNotNull(releaseSigningProps)
    val missing = props.filterValues { it.isBlank() }.keys
    require(missing.isEmpty()) { "Missing release signing fields: ${missing.joinToString(", ")}" }
    val rawPath = props.getValue("storeFile")
    val resolved = File(rawPath).let { if (it.isAbsolute) it else rootProject.file(rawPath) }
    require(resolved.isFile) { "Release keystore file not found: $resolved" }
    resolved
} else {
    null
}

android {
    namespace = "cn.ogay.wta"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "cn.ogay.wta"
        minSdk = 31
        targetSdk = 37
        versionCode = wtaVersionCode
        versionName = wtaVersionName
    }

    if (useReleaseSigning) {
        val props = checkNotNull(releaseSigningProps)
        signingConfigs {
            create("release") {
                storeFile = checkNotNull(releaseStoreFile)
                storePassword = props.getValue("storePassword")
                keyAlias = props.getValue("keyAlias")
                keyPassword = props.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (localRelease) {
                applicationIdSuffix = ".localrelease"
                signingConfig = signingConfigs.getByName("debug")
            } else if (useReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
        viewBinding = true
    }
}

androidComponents {
    onVariants { variant ->
        val label = if (localRelease && variant.buildType == "release") "release-local" else variant.name
        variant.outputs.forEach { output ->
            output.outputFileName.set("WuwaTappoAndroid-$label-$wtaVersionName.apk")
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.google.material)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.libsu.service)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

// A separate JVM keeps timings out of unit-test assertions and benchmark code out of both APKs.
tasks.register<JavaExec>("localBaseline") {
    group = "verification"
    description = "Measure synthetic catalog, room and overlay workloads on this development JVM."
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    mainClass.set("cn.ogay.wta.benchmark.LocalBaselineKt")
    minHeapSize = "256m"
    maxHeapSize = "512m"
}
