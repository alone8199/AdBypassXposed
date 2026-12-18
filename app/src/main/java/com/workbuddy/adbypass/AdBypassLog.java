package com.workbuddy.adbypass;

import android.content.Context;
import android.os.Build;
import android.os.Environment;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 把模块运行日志与崩溃堆栈写到设备文件, 便于安装后排查闪退。
 * 候选目录按优先级尝试, 只要有一个可写即可。
 */
public final class AdBypassLog {
    public static final String FOLDER = "AdBypassXposed";
    private static final Object LOCK = new Object();
    private static final List<File> DIRS = new ArrayList<File>();
    private static final long MAX_BYTES = 512L * 1024L;
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA);
    private static boolean initialized;

    private AdBypassLog() {}

    public static void init(Context ctx) {
        synchronized (LOCK) {
            if (initialized) return;
            initialized = true;
            try {
                addDir(new File(Environment.getExternalStorageDirectory(), "Download/" + FOLDER));
                addDir(new File(Environment.getExternalStorageDirectory(), FOLDER));
            } catch (Throwable ignored) {
            }
            attachContext(ctx);
            i("AdBypass", "=== module loaded === ver=1.1 pkg=com.yuechangxiangv.app"
                    + " device=" + Build.MANUFACTURER + "/" + Build.MODEL
                    + " sdk=" + Build.VERSION.SDK_INT
                    + " dirs=" + DIRS.toString());
        }
    }

    public static void attachContext(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            try {
                File f = ctx.getExternalFilesDir(FOLDER);
                if (f != null) addDir(f);
            } catch (Throwable ignored) {
            }
            try {
                addDir(new File(ctx.getFilesDir(), FOLDER));
            } catch (Throwable ignored) {
            }
        }
    }

    private static void addDir(File dir) {
        if (dir == null || DIRS.contains(dir)) return;
        try {
            if (!dir.exists() && !dir.mkdirs()) return;
            File probe = new File(dir, ".write_test");
            FileWriter w = new FileWriter(probe);
            w.close();
            if (!probe.delete() && probe.exists()) return;
            DIRS.add(dir);
        } catch (Throwable ignored) {
        }
    }

    /** Download/AdBypassXposed/disable 存在时, 模块只记日志不生效, 便于闪退时紧急恢复。 */
    public static boolean isDisabled() {
        synchronized (LOCK) {
            for (File dir : DIRS) {
                try {
                    if (new File(dir, "disable").exists()) return true;
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    public static void i(String tag, String msg) {
        log("I", tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable t) {
        log("E", tag, msg, t);
    }

    public static void crash(String where, Thread thread, Throwable t) {
        log("F", "Crash", "uncaught in " + where + " / thread=" + (thread == null ? "?" : thread.getName()), t);
    }

    private static void log(String level, String tag, String msg, Throwable t) {
        String line;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(FMT.format(new Date())).append(' ')
                    .append(level).append('/').append(tag).append(" [")
                    .append(Thread.currentThread().getName()).append("] ")
                    .append(msg);
            if (t != null) {
                StringWriter sw = new StringWriter();
                PrintWriter pw = new PrintWriter(sw);
                t.printStackTrace(pw);
                pw.flush();
                sb.append('\n').append(sw.toString());
            }
            line = sb.toString();
        } catch (Throwable ignored) {
            line = level + "/" + tag + " " + msg;
        }
        synchronized (LOCK) {
            for (File dir : DIRS) {
                writeAppend(new File(dir, "AdBypass.log"), line);
                if ("F".equals(level)) {
                    String name = "crash_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA)
                            .format(new Date()) + ".log";
                    writeAppend(new File(dir, name), line);
                }
            }
        }
    }

    private static void writeAppend(File file, String line) {
        BufferedWriter w = null;
        try {
            if (file.exists() && file.length() > MAX_BYTES) {
                File old = new File(file.getParentFile(), file.getName() + ".1");
                if (old.exists()) old.delete();
                file.renameTo(old);
            }
            w = new BufferedWriter(new FileWriter(file, true));
            w.write(line);
            w.newLine();
            w.flush();
        } catch (Throwable ignored) {
        } finally {
            if (w != null) {
                try { w.close(); } catch (Throwable ignored) {}
            }
        }
    }
}
