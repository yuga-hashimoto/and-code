package com.yugahashimoto.andcode.agentdisplay;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * The file AndCode polls to learn the display ID: {@code {"displayId":N,"pid":P,"version":V}}.
 *
 * <p>Written to a temporary name and renamed, so a reader sees either no file or the whole file,
 * never half of it. The writer removes it on every clean way out; AndCode additionally deletes any
 * old copy before it starts a helper, because a killed helper cannot clean up after itself.
 */
final class StateFile {
    static final String NAME = "state.json";

    private final File directory;

    StateFile(File directory) {
        this.directory = directory;
    }

    static String toJson(int displayId, int pid, int version) {
        return "{\"displayId\":" + displayId + ",\"pid\":" + pid + ",\"version\":" + version + "}";
    }

    void write(String json) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("cannot create " + directory);
        }
        File temporary = new File(directory, NAME + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!temporary.renameTo(new File(directory, NAME))) {
            throw new IOException("cannot rename " + temporary + " to " + NAME);
        }
    }

    void delete() {
        new File(directory, NAME).delete();
        new File(directory, NAME + ".tmp").delete();
    }
}
