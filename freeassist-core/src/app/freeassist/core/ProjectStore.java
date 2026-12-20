package app.freeassist.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Saves/loads a ProjectContext as one JSON file. Writes to a temp file first, so a crash cannot corrupt it. */
public final class ProjectStore {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    public static void save(ProjectContext c, File file) throws IOException {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("version", Integer.valueOf(1));
        m.put("projectName", c.projectName);
        m.put("summary", c.summary);
        m.put("architecture", c.architecture);
        m.put("currentTask", c.currentTask);
        m.put("summarizedMessageCount", Integer.valueOf(c.summarizedMessageCount));
        m.put("nextSteps", new ArrayList<Object>(c.nextSteps));
        m.put("decisions", new ArrayList<Object>(c.decisions));

        List<Object> tasks = new ArrayList<Object>();
        for (ProjectContext.Task t : c.tasks) {
            Map<String, Object> o = new LinkedHashMap<String, Object>();
            o.put("title", t.title);
            o.put("status", t.status.name());
            tasks.add(o);
        }
        m.put("tasks", tasks);

        List<Object> msgs = new ArrayList<Object>();
        for (ProjectContext.Message x : c.messages) {
            Map<String, Object> o = new LinkedHashMap<String, Object>();
            o.put("role", x.role);
            o.put("provider", x.provider);
            o.put("content", x.content);
            msgs.add(o);
        }
        m.put("messages", msgs);

        List<Object> files = new ArrayList<Object>();
        for (Map.Entry<String, String> e : c.files.entrySet()) {
            Map<String, Object> o = new LinkedHashMap<String, Object>();
            o.put("path", e.getKey());
            o.put("content", e.getValue());
            files.add(o);
        }
        m.put("files", files);

        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(Json.write(m).getBytes(UTF8));
            out.getFD().sync();
        } finally {
            out.close();
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Returns an empty context if the file does not exist yet. */
    public static ProjectContext load(File file) throws IOException {
        ProjectContext c = new ProjectContext();
        if (!file.exists()) return c;
        byte[] data = new byte[(int) file.length()];
        FileInputStream in = new FileInputStream(file);
        try {
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
        } finally {
            in.close();
        }
        Map<String, Object> m = Json.asMap(Json.parse(new String(data, UTF8)));
        if (m == null) throw new IOException("Project file is not a JSON object");
        c.projectName = Json.str(m, "projectName", "");
        c.summary = Json.str(m, "summary", "");
        c.architecture = Json.str(m, "architecture", "");
        c.currentTask = Json.str(m, "currentTask", "");
        Object sm = m.get("summarizedMessageCount");
        if (sm instanceof Number) c.summarizedMessageCount = ((Number) sm).intValue();
        addStrings(Json.asList(m.get("nextSteps")), c.nextSteps);
        addStrings(Json.asList(m.get("decisions")), c.decisions);

        List<Object> tasks = Json.asList(m.get("tasks"));
        if (tasks != null) for (Object t : tasks) {
            Map<String, Object> o = Json.asMap(t);
            if (o == null) continue;
            ProjectContext.TaskStatus st;
            try { st = ProjectContext.TaskStatus.valueOf(Json.str(o, "status", "TODO")); }
            catch (IllegalArgumentException e) { st = ProjectContext.TaskStatus.TODO; }
            c.addTask(Json.str(o, "title", ""), st);
        }
        List<Object> msgs = Json.asList(m.get("messages"));
        if (msgs != null) for (Object x : msgs) {
            Map<String, Object> o = Json.asMap(x);
            if (o == null) continue;
            c.addMessage(Json.str(o, "role", "user"), Json.str(o, "provider", ""), Json.str(o, "content", ""));
        }
        List<Object> files = Json.asList(m.get("files"));
        if (files != null) for (Object f : files) {
            Map<String, Object> o = Json.asMap(f);
            if (o == null) continue;
            c.putFile(Json.str(o, "path", ""), Json.str(o, "content", ""));
        }
        return c;
    }

    private static void addStrings(List<Object> src, List<String> dst) {
        if (src == null) return;
        for (Object o : src) if (o instanceof String) dst.add((String) o);
    }
}
