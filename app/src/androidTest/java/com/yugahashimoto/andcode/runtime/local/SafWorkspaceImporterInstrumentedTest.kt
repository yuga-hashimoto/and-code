package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SafWorkspaceImporterInstrumentedTest {
    @Test
    fun importingSameNamePreservesExistingWorkspace() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = createTempDir(prefix = "saf-import-", directory = context.cacheDir)
        try {
            val existing = File(runtime, "workspace/demo").apply { mkdirs() }
            File(existing, KEEP_FILE_NAME).writeText("important unsaved work")
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            val tree = Uri.parse("content://$testPackage.saf-fixture/tree/root")

            val imported = SafWorkspaceImporter(context, runtime).importTree(tree)

            assertEquals("important unsaved work", File(existing, KEEP_FILE_NAME).readText())
            assertNotEquals(existing.canonicalPath, imported.canonicalPath)
            assertEquals("selected file", File(imported, "readme.txt").readText())
            assertTrue(imported.isDirectory)
        } finally {
            runtime.deleteRecursively()
        }
    }

    @Test
    fun rejectsProviderNamesThatEscapeWorkspace() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = createTempDir(prefix = "saf-escape-", directory = context.cacheDir)
        try {
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            val tree = Uri.parse("content://$testPackage.saf-fixture/tree/escape")
            assertThrows(IllegalArgumentException::class.java) { SafWorkspaceImporter(context, runtime).importTree(tree) }
            assertFalse(File(runtime, "workspace/escaped.txt").exists())
        } finally {
            runtime.deleteRecursively()
        }
    }

    @Test
    fun failedImportRemovesOnlyTheIncompleteCopy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = createTempDir(prefix = "saf-failure-", directory = context.cacheDir)
        try {
            val existing = File(runtime, "workspace/demo").apply { mkdirs() }
            File(existing, KEEP_FILE_NAME).writeText("existing")
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            val tree = Uri.parse("content://$testPackage.saf-fixture/tree/unreadable")
            assertThrows(Exception::class.java) { SafWorkspaceImporter(context, runtime).importTree(tree) }
            assertEquals("existing", File(existing, KEEP_FILE_NAME).readText())
            assertEquals(listOf("demo"), requireNotNull(File(runtime, WORKSPACE_DIR).list()).toList())
        } finally {
            runtime.deleteRecursively()
        }
    }

    @Test
    fun providerListingFailureDoesNotReportASuccessfulEmptyImport() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = createTempDir(prefix = "saf-list-failure-", directory = context.cacheDir)
        try {
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            val tree = Uri.parse("content://$testPackage.saf-fixture/tree/listfail")
            assertThrows(Exception::class.java) { SafWorkspaceImporter(context, runtime).importTree(tree) }
            assertTrue(requireNotNull(File(runtime, WORKSPACE_DIR).list()).isEmpty())
        } finally {
            runtime.deleteRecursively()
        }
    }

    @Test
    fun cursorFailureAfterAChildDoesNotPublishPartialImport() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = createTempDir(prefix = "saf-partial-", directory = context.cacheDir)
        try {
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            val authority = "$testPackage.saf-fixture"
            val tree = Uri.parse("content://$authority/tree/partial")
            context.contentResolver.call(authority, "resetPartialCount", null, null)
            val failure = assertThrows(Exception::class.java) { SafWorkspaceImporter(context, runtime).importTree(tree) }
            val count = context.contentResolver.call(authority, "partialCount", null, null)?.getInt("count") ?: 0
            assertTrue("Provider must open a child before the cursor fails: $failure", count > 0)
            assertTrue(requireNotNull(File(runtime, WORKSPACE_DIR).list()).isEmpty())
        } finally {
            runtime.deleteRecursively()
        }
    }

    @Test
    fun unknownDocumentTypeIsNotSilentlySkipped() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = createTempDir(prefix = "saf-unknown-", directory = context.cacheDir)
        try {
            val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
            val tree = Uri.parse("content://$testPackage.saf-fixture/tree/unknown")
            assertThrows(Exception::class.java) { SafWorkspaceImporter(context, runtime).importTree(tree) }
            assertTrue(requireNotNull(File(runtime, WORKSPACE_DIR).list()).isEmpty())
        } finally {
            runtime.deleteRecursively()
        }
    }

    private companion object {
        private const val KEEP_FILE_NAME = "keep.txt"
        private const val WORKSPACE_DIR = "workspace"
    }
}
