pluginManagement {
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.google.devtools.ksp") {
                requested.version?.let { useModule("com.google.devtools.ksp:symbol-processing-gradle-plugin:$it") }
            }
        }
    }
    repositories {
        // Limit KSP resolution to its implementation's publishing repository.
        // Don't let a transient response from another repository block their resolution.
        exclusiveContent {
            forRepository { mavenCentral() }
            filter { includeGroup("com.google.devtools.ksp") }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "AndCode"
include(":app")
include(":benchmark")
