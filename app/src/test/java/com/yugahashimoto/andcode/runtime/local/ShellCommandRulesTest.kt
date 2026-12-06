package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellCommandRulesTest {
    @Test
    fun `a rule covers the same command and longer ones`() {
        assertTrue(ShellCommandRules.matches("git status", "git status"))
        assertTrue(ShellCommandRules.matches("git status", "git status --short"))
        assertTrue(ShellCommandRules.matches("npm test", "  npm   test  -- --watch"))
    }

    @Test
    fun `words must match whole`() {
        assertFalse(ShellCommandRules.matches("git status", "git statusfoo"))
        assertFalse(ShellCommandRules.matches("git status", "git"))
        assertFalse(ShellCommandRules.matches("npm test", "npm testing"))
    }

    @Test
    fun `chained, piped, substituted and redirected commands never match`() {
        listOf(
            "git status; rm -rf ~",
            "git status && rm -rf ~",
            "git status || rm -rf ~",
            "git status | sh",
            "git status & rm -rf ~",
            "git status\nrm -rf ~",
            "git status \$(rm -rf ~)",
            "git status `rm -rf ~`",
            "git status > /etc/passwd",
            "git status < input",
            "! git status",
            "git status \\\nrm -rf ~",
        ).forEach { command ->
            assertFalse(command, ShellCommandRules.matches("git status", command))
            assertNull(command, ShellCommandRules.ruleFor(command))
        }
    }

    @Test
    fun `the remembered rule is the first two words of a simple command`() {
        assertEquals("git status", ShellCommandRules.ruleFor("git status --short"))
        assertEquals("ls", ShellCommandRules.ruleFor("ls"))
        assertNull(ShellCommandRules.ruleFor("   "))
    }

    @Test
    fun `an empty rule matches nothing`() {
        assertFalse(ShellCommandRules.matches("", "git status"))
        assertFalse(ShellCommandRules.matches("   ", "git status"))
    }

    @Test
    fun `programs that run other code are never matched or remembered`() {
        listOf(
            "bash -c ls",
            "/bin/sh -c ls",
            "FOO=1 sh -c ls",
            "\"sh\" -c ls",
            "python3.12 -c 1",
            "busybox sh",
            "sh -c ls",
            "env ls",
            "xargs ls",
            "sudo ls",
            "python3 -c 1",
            "node -e 1",
            "ionice -c3 rm -rf ~",
            "/usr/bin/strace ls",
            "proot ls",
        ).forEach {
                command ->
            assertFalse(command, ShellCommandRules.matches(command.substringBefore(' '), command))
            assertNull(command, ShellCommandRules.ruleFor(command))
        }
    }

    @Test
    fun `tabs separate words and a dollar sign is refused`() {
        assertTrue(ShellCommandRules.matches("git status", "git\tstatus"))
        assertFalse(ShellCommandRules.matches("echo", "echo \$HOME"))
    }

    @Test
    fun `only ASCII whitespace separates words, as in the hook`() {
        assertTrue(ShellCommandRules.matches("git status", "git\u000Bstatus"))
        // A Unicode space stays inside the word on both sides (jq's \\s would split on it, Kotlin's would not).
        assertFalse(ShellCommandRules.matches("git status", "git\u3000status"))
    }

    @Test
    fun `a rule without words covers the whole tool`() {
        assertTrue(ShellCommandRules.isToolWide(null))
        assertTrue(ShellCommandRules.isToolWide(" "))
        assertFalse(ShellCommandRules.isToolWide("git status"))
    }
}
