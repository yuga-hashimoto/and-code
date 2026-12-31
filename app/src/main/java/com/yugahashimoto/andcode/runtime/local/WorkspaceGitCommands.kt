package com.yugahashimoto.andcode.runtime.local

/**
 * The Git steps the Files screen's Git section runs in an on-device workspace (issue #1073):
 * list, switch and create branches, pull and push.
 *
 * Unlike [WorkspaceGit], which only reads, these change the repository, so each one is a single
 * plain Git command the user asked for by tapping it. They run without a terminal, so Git is told
 * never to prompt: a missing credential fails with Git's own message instead of hanging until the
 * runner's timeout.
 */
object WorkspaceGitCommands {
    /** Local branches, one per line, current one included. */
    const val BRANCHES_SCRIPT = "git branch --format='%(refname:short)'"

    /** Fast-forward only, so a pull never leaves a merge or a conflict to sort out on the phone. */
    const val PULL_SCRIPT = "$NO_PROMPT git pull --ff-only"

    /**
     * Pushes the current branch. A branch with no upstream yet (one just created here) is pushed to
     * `origin` under its own name and tracked from then on, which is what a first push needs.
     */
    const val PUSH_SCRIPT =
        "if git rev-parse --abbrev-ref --symbolic-full-name '@{u}' >/dev/null 2>&1; " +
            "then $NO_PROMPT git push; " +
            "else $NO_PROMPT git push --set-upstream origin HEAD; fi"

    /** A detached HEAD is listed as `(HEAD detached at …)` or `(no branch)`; it is not a branch to switch to. */
    fun parseBranches(output: String): List<String> =
        output.lineSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("(HEAD detached") && it != "(no branch)" }
            .distinct()
            .toList()

    /**
     * `git switch` refuses to throw away local changes, and says so; that message is shown as is.
     * Callers check [isPlausibleBranchName] first, so the name cannot be read as an option.
     */
    fun switchScript(branch: String): String = "git switch ${quote(branch)}"

    /** Creates [branch] from the current commit and switches to it. */
    fun createScript(branch: String): String = "git switch -c ${quote(branch)}"

    /**
     * Whether [name] can be offered to Git as a new branch at all. Git checks the full rules itself
     * (`git check-ref-format`); this only keeps out what would make the command mean something else.
     */
    fun isPlausibleBranchName(name: String): Boolean =
        name.isNotBlank() && !name.startsWith("-") && name.none { it.isWhitespace() || it.isISOControl() }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

private const val NO_PROMPT = "GIT_TERMINAL_PROMPT=0"
