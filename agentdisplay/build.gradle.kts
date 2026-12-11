// The agent display helper: a tiny program AndCode pushes to the device and starts as the `shell`
// user through `app_process`, so it can create a virtual display (see DisplayHost). It is an
// "application" module only because that is how Gradle turns Java into a dex-carrying APK; it has
// no activities, no resources and no launcher entry, and it is never installed. The :app module
// embeds the unsigned release APK as an asset (see embedAgentDisplayHelper in app/build.gradle.kts).
//
// Plain Java on purpose: no Kotlin plugin means no Kotlin stdlib in the dex, which keeps the APK to
// a few kilobytes and the code easy to review. Built from source, nothing downloaded.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.yugahashimoto.andcode.agentdisplay"
    compileSdk = 35

    // Same as :app: F-Droid's scanner rejects the dependency metadata signing block.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    defaultConfig {
        // Not AndCode's application ID: this is a different program that is never installed.
        applicationId = "com.yugahashimoto.andcode.agentdisplay"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1"
    }

    buildTypes {
        release {
            // app_process loads the dex straight from the APK path and checks no signature, so the
            // release APK stays unsigned (which also keeps it reproducible). Minifying is off so
            // that Main, which is only ever named on the app_process command line, cannot be
            // removed or renamed.
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
