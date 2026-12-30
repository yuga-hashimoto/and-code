package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.R

/**
 * Selectable groups of optional development packages installed on top of the required runtime
 * packages.
 *
 * Package lists and approximate arm64 installed sizes (including transitive dependencies) live
 * here as the single source of truth for the Alpine and Debian installers, diagnostics checks,
 * agent context notes, and the local runtime screen.
 */
enum class DevelopmentToolGroup(
    val id: String,
    val contextName: String,
    val displayNameRes: Int,
    val contentsRes: Int,
    val alpinePackages: List<String>,
    val debianPackages: List<String>,
    val alpineSizeMb: Int,
    val debianSizeMb: Int,
    val diagnosticToolIds: Set<String>,
) {
    BASICS(
        id = "basics",
        contextName = "Basics",
        displayNameRes = R.string.tool_group_basics_name,
        contentsRes = R.string.tool_group_basics_contents,
        alpinePackages =
            listOf(
                "tree",
                "file",
                "less",
                "nano",
                "vim",
                "github-cli",
                "patch",
                "zip",
                "unzip",
                "sqlite",
                "util-linux",
                "gcompat",
            ),
        debianPackages =
            listOf(
                "tree",
                "file",
                "less",
                "nano",
                "vim",
                "gh",
                "patch",
                "zip",
                "unzip",
                "sqlite3",
                "util-linux",
            ),
        alpineSizeMb = 90,
        debianSizeMb = 95,
        diagnosticToolIds = emptySet(),
    ),
    ANDROID_JAVA(
        id = "android-java",
        contextName = "Android and Java",
        displayNameRes = R.string.tool_group_android_java_name,
        contentsRes = R.string.tool_group_android_java_contents,
        // Gradle is installed separately by GradleInstaller so Alpine does not pull in openjdk21.
        alpinePackages = listOf("openjdk17"),
        debianPackages = listOf("openjdk-17-jdk-headless", "gradle"),
        alpineSizeMb = 430,
        debianSizeMb = 405,
        diagnosticToolIds = setOf("java", "gradle"),
    ),
    NODE_JS(
        id = "nodejs",
        contextName = "Node.js",
        displayNameRes = R.string.tool_group_nodejs_name,
        contentsRes = R.string.tool_group_nodejs_contents,
        alpinePackages = listOf("nodejs", "npm"),
        debianPackages = listOf("nodejs", "npm"),
        alpineSizeMb = 65,
        debianSizeMb = 195,
        diagnosticToolIds = setOf("node", "npm"),
    ),
    PYTHON(
        id = "python",
        contextName = "Python",
        displayNameRes = R.string.tool_group_python_name,
        contentsRes = R.string.tool_group_python_contents,
        alpinePackages = listOf("py3-pip"),
        debianPackages = listOf("python3-pip"),
        alpineSizeMb = 6,
        debianSizeMb = 12,
        diagnosticToolIds = emptySet(),
    ),
    C_CPP(
        id = "c-cpp",
        contextName = "C/C++",
        displayNameRes = R.string.tool_group_c_cpp_name,
        contentsRes = R.string.tool_group_c_cpp_contents,
        alpinePackages = listOf("gcc", "g++", "musl-dev", "make", "cmake", "pkgconf"),
        debianPackages = listOf("gcc", "g++", "libc6-dev", "make", "cmake", "pkg-config"),
        alpineSizeMb = 290,
        debianSizeMb = 320,
        diagnosticToolIds = setOf("make", "gcc"),
    ),
    GO(
        id = "go",
        contextName = "Go",
        displayNameRes = R.string.tool_group_go_name,
        contentsRes = R.string.tool_group_go_contents,
        alpinePackages = listOf("go"),
        debianPackages = listOf("golang-go"),
        alpineSizeMb = 350,
        debianSizeMb = 460,
        diagnosticToolIds = setOf("go"),
    ),
    ;

    fun approximateSizeMb(includeDebian: Boolean): Int = if (includeDebian) alpineSizeMb + debianSizeMb else alpineSizeMb

    companion object {
        val ALL: Set<DevelopmentToolGroup> = entries.toSet()

        fun fromId(id: String): DevelopmentToolGroup? = entries.firstOrNull { it.id == id }

        fun fromIds(ids: Iterable<String>): Set<DevelopmentToolGroup> = ids.mapNotNull(::fromId).toSet()

        fun toIds(groups: Iterable<DevelopmentToolGroup>): Set<String> =
            entries.filter { it in groups }.mapTo(linkedSetOf(), DevelopmentToolGroup::id)

        fun alpinePackages(groups: Set<DevelopmentToolGroup>): List<String> =
            entries.filter { it in groups }.flatMap { it.alpinePackages }.distinct()

        fun debianPackages(groups: Set<DevelopmentToolGroup>): List<String> =
            entries.filter { it in groups }.flatMap { it.debianPackages }.distinct()

        fun includesGradle(groups: Set<DevelopmentToolGroup>): Boolean = ANDROID_JAVA in groups
    }
}

/** Snapshot of the installed runtime environment and its development tool groups for the UI. */
data class LocalRuntimeEnvironmentState(
    val environmentInstalled: Boolean = false,
    /** Groups installed in the Alpine environment (matched by diagnostics checks and row status). */
    val installedAlpineToolGroups: Set<DevelopmentToolGroup> = emptySet(),
    /** Groups installed in Antigravity's Debian environment, or empty when Antigravity is not installed. */
    val installedDebianToolGroups: Set<DevelopmentToolGroup> = emptySet(),
    /** Installed Alpine groups scheduled to be left out at the next rebuild. */
    val excludedToolGroupsOnRebuild: Set<DevelopmentToolGroup> = emptySet(),
    /** Whether Antigravity's Debian environment is installed alongside Alpine. */
    val includesDebian: Boolean = false,
    /** Whether the user has chosen groups before; an empty choice then stays empty. */
    val toolGroupsChosen: Boolean = false,
)
