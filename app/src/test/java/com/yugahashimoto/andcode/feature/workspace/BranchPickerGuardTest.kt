package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.api.OpenCodeVcsInfo
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BranchPickerGuardTest {
    private val base = WorkspaceExplorerUiState(workspace = WorkspaceRef("/repo", "repo", "/repo"), gitActions = true)

    @Test
    fun `a repository on a branch opens the picker`() {
        assertTrue(base.copy(vcsInfo = OpenCodeVcsInfo("main", "main")).canOpenBranchPicker())
    }

    @Test
    fun `a detached HEAD with no local branches still opens it, to create a branch there`() {
        assertTrue(base.copy(vcsInfo = OpenCodeVcsInfo(null, null), branches = emptyList()).canOpenBranchPicker())
    }

    @Test
    fun `a folder that is not a repository, a running step or a remote runtime does not`() {
        assertFalse(base.copy(vcsInfo = null).canOpenBranchPicker())
        assertFalse(base.copy(vcsInfo = OpenCodeVcsInfo("main", "main"), gitRunning = GitAction.PULL).canOpenBranchPicker())
        assertFalse(base.copy(vcsInfo = OpenCodeVcsInfo("main", "main"), gitActions = false).canOpenBranchPicker())
    }
}
