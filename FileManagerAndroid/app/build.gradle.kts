plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "ru.miacomsoft.filemanager_android"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "ru.miacomsoft.filemanager_android"
        minSdk = 24
        targetSdk = 28
        versionCode = 2
        versionName = "1.0.1-filemanager"
    }

    signingConfigs {
        create("projectDebugKey") {
            storeFile = rootProject.file("tools/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("projectDebugKey")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("projectDebugKey")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    lint {
        // targetSdk 28 is intentional: it keeps legacy shared-storage access
        // for the file manager on Android 10+ TV boxes.  Lint's Play Store
        // target-SDK check is not relevant for this sideloaded agent.
        checkReleaseBuilds = false
        abortOnError = false
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    // No external libraries: only Android framework APIs are used.
}
