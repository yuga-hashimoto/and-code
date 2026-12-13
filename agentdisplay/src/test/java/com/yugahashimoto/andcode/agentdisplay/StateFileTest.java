package com.yugahashimoto.andcode.agentdisplay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class StateFileTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void jsonHasTheThreeFieldsAndroidCodeReads() {
        assertEquals("{\"displayId\":7,\"pid\":4242,\"version\":1}", StateFile.toJson(7, 4242, 1));
    }

    @Test
    public void writesTheWholeFileAndLeavesNoTemporaryCopy() throws Exception {
        File directory = new File(folder.getRoot(), "state");
        new StateFile(directory).write("{\"displayId\":3}");
        File written = new File(directory, StateFile.NAME);
        assertEquals("{\"displayId\":3}", new String(Files.readAllBytes(written.toPath()), StandardCharsets.UTF_8));
        assertFalse(new File(directory, StateFile.NAME + ".tmp").exists());
    }

    @Test
    public void deleteRemovesTheFile() throws Exception {
        StateFile state = new StateFile(folder.getRoot());
        state.write("{}");
        state.delete();
        assertFalse(new File(folder.getRoot(), StateFile.NAME).exists());
        assertTrue(folder.getRoot().isDirectory());
    }
}
