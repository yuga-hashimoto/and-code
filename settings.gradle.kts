pluginManagement {
    repositories {
        // KSP's marker and implementation are both available from Central.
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
