package com.zaka.rtk;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 运行日志：内存环形（给 UI 轮询）+ 落盘（原版只存内存，进程一死就没了）。
 * 文件超过 512 KB 轮转为 rkbot.log.1。
 */
public final class Bus {

    private static final int RING = 400;
    private static final long MAX_FILE = 512L * 1024L;

    public static final List<String> LOGS = Collections.synchronizedList(new ArrayList<String>());
    public static volatile boolean running = false;

    private static File logFile;
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);

    private Bus() {
    }

    public static void init(Context c) {
        if (logFile == null && c != null) {
            logFile = new File(c.getFilesDir(), "rkbot.log");
        }
    }

    public static File file() {
        return logFile;
    }

    public static void log(String s) {
        if (s == null) return;
        String line = TS.format(new Date()) + "  " + s;
        LOGS.add(line);
        while (LOGS.size() > RING) LOGS.remove(0);
        append(line);
    }

    private static synchronized void append(String line) {
        if (logFile == null) return;
        try {
            if (logFile.length() > MAX_FILE) {
                File old = new File(logFile.getParentFile(), "rkbot.log.1");
                if (old.exists() && !old.delete()) {
                    // 删不掉就追加，别把日志搞丢
                }
                logFile.renameTo(old);
            }
            FileOutputStream fos = new FileOutputStream(logFile, true);
            try {
                Writer w = new OutputStreamWriter(fos, StandardCharsets.UTF_8);
                w.write(line);
                w.write('\n');
                w.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
            // 落盘失败不影响主流程
        }
    }

    public static String dump() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOGS) {
            for (String s : LOGS) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    public static void clear(Context c) {
        LOGS.clear();
        if (c != null) init(c);
        if (logFile != null) {
            //noinspection ResultOfMethodCallIgnored
            logFile.delete();
            File old = new File(logFile.getParentFile(), "rkbot.log.1");
            //noinspection ResultOfMethodCallIgnored
            old.delete();
        }
    }
}
