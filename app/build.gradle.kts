import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

// Local test builds must be distinguishable: every build gets a timestamped
// test version and a monotonically increasing versionCode. Pass
// -PwtaBuildStamp=... to reproduce a specific label.
val wtaBuildStamp = providers.gradleProperty("wtaBuildStamp").orNull
    ?: LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
val wtaVersionName = "0.2.0-test.$wtaBuildStamp"
val wtaBuildTime = runCatching {
    LocalDateTime.parse(wtaBuildStamp, DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
}.getOrNull()
val wtaVersionCode = 1_000_000 + (
    (wtaBuildTime ?: LocalDateTime.now()).atZone(ZoneId.systemDefault()).toEpochSecond() - 1_767_225_600L
    ).toInt()

// Local shrinker smoke tests can update this machine's Debug install. Never sign a normal release this way.
val localRelease = providers.gradleProperty("wtaLocalRelease").orNull == "true"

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

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (localRelease) {
                applicationIdSuffix = ".localrelease"
                signingConfig = signingConfigs.getByName("debug")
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
