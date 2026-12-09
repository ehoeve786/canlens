plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.ehoeve.canlens"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ehoeve.canlens"
        minSdk = 29
        targetSdk = 36
        // CI passes the run number, so every CI build installs over the previous one; a local build is 1 unless
        // given -PversionCode, so it installs over a CI build only with a higher number
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = "0.1." + versionCode
        // emulator tests (app/src/androidTest), run by CI's emulator job
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The release key, when CI has one in its secrets (RELEASE_KEYSTORE is the path of the keystore file it writes).
    val releaseKeystore = providers.environmentVariable("RELEASE_KEYSTORE").orNull
    signingConfigs {
        // A key kept in the repository: debug builds from CI and from any PC are signed alike and update each other.
        // Anyone with the repository can sign with it, so it is not for builds handed out to others.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (releaseKeystore != null) create("release") {
            storeFile = file(releaseKeystore)
            storePassword = providers.environmentVariable("RELEASE_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("RELEASE_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("RELEASE_KEY_PASSWORD").get()
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("debug") }
        // with the release key when there is one; without it only when asked for (-PallowDebugSignedRelease=true: a
        // fork's CI, a test of R8), as anyone can sign with the debug key and its APK would install over the real one
        release {
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
            // R8: unused code and resources out, the rest shortened. Debug builds stay as they are.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures { compose = true }
    testOptions { animationsDisabled = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1,DEPENDENCIES,LICENSE*,NOTICE*}" } }
    // no baseline: any lint warning fails the lint job
    lint {
        warningsAsErrors = true
        abortOnError = true
        // these follow what Google and Maven publish, not this code: a new release would fail a build nobody changed
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

// A release APK signed with the debug key only when asked for: the key is in the repository, so anyone could sign an
// update for it. Debug builds are not affected.
if (providers.environmentVariable("RELEASE_KEYSTORE").orNull == null &&
    !providers.gradleProperty("allowDebugSignedRelease").map { it.toBoolean() }.getOrElse(false)) {
    tasks.matching { it.name == "packageRelease" || it.name == "signReleaseBundle" }.configureEach {
        doFirst {
            throw GradleException("No release key (RELEASE_KEYSTORE): a release build signed with the debug key needs -PallowDebugSignedRelease=true")
        }
    }
}

// AGP 9 compiles Kotlin itself; its JVM target follows compileOptions
kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
        )
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(variantOf(libs.zstd.jni) { artifactType("aar") })
    implementation(libs.commons.compress)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
