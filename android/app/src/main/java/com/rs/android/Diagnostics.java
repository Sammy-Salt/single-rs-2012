package com.rs.android;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * On-screen and on-disk diagnostics.
 *
 * The port has never run on a physical phone, and when it hangs the only
 * evidence is in logcat, which a phone user cannot read. This collects the few
 * facts that tell a memory problem from a slow load from a dead thread, and
 * draws them over the game (see GameSurfaceView.drawOverlay) so a screenshot is
 * enough to diagnose it. The same text is appended to diagnostics.txt in the
 * app's external files directory.
 */
final class Diagnostics {

    private static final int MAX_EVENTS = 4;
    private static final long SAMPLE_MS = 3000;
    private static final long SNAPSHOT_MS = 30000;

    private static final ArrayDeque<String> events = new ArrayDeque<>();
    private static volatile File logFile;
    private static volatile boolean started;
    private static final long startMs = System.currentTimeMillis();

    private static volatile String hotFrame = "sampling...";
    private static volatile String lastServerLine = "";
    private static volatile String heapLine = "";

    private Diagnostics() {}

    static void start(Context context) {
        if (started) return;
        started = true;
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir == null) dir = context.getFilesDir();
            logFile = new File(dir, "diagnostics.txt");
            //noinspection ResultOfMethodCallIgnored
            logFile.delete();
        } catch (Throwable ignored) {
            // On-screen output still works without the file.
        }

        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            note("CRASH in " + thread.getName() + ": " + describe(error));
            if (previous != null) previous.uncaughtException(thread, error);
        });

        // The world server reports through System.out/err, which Android sends
        // to logcat. Tee both so the last line and any error reach the screen.
        System.setOut(new PrintStream(new LineTee(System.out, false), true));
        System.setErr(new PrintStream(new LineTee(System.err, true), true));

        note("DIAG BUILD 2: " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + "), heap limit " + maxMb() + " MB");

        Thread sampler = new Thread(Diagnostics::sampleLoop, "RS2012-Diagnostics");
        sampler.setDaemon(true);
        sampler.start();
    }

    /** Records a milestone or error; shown on screen and written to the file. */
    static void note(String message) {
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        String line = "+" + ((System.currentTimeMillis() - startMs) / 1000) + "s [" + usedMb + "MB] " + message;
        synchronized (events) {
            events.addLast(line);
            while (events.size() > MAX_EVENTS) events.removeFirst();
        }
        Log.w(AndroidLoader.TAG, "diag: " + line);
        append(line);
    }

    /** Lines to draw over the game, oldest first. */
    static List<String> overlayLines() {
        List<String> out = new ArrayList<>();
        out.add(heapLine + "  +" + ((System.currentTimeMillis() - startMs) / 1000) + "s");
        out.add("busy: " + hotFrame);
        if (!lastServerLine.isEmpty()) out.add("server: " + lastServerLine);
        synchronized (events) {
            out.addAll(events);
        }
        return out;
    }

    static String describe(Throwable t) {
        String text = t.getClass().getSimpleName();
        if (t.getMessage() != null) text += ": " + t.getMessage();
        return clip(text, 110);
    }

    private static String clip(String s, int max) {
        s = s.replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static long maxMb() {
        return Runtime.getRuntime().maxMemory() / (1024 * 1024);
    }

    private static synchronized void append(String line) {
        File f = logFile;
        if (f == null) return;
        try (FileWriter w = new FileWriter(f, true)) {
            w.write(line);
            w.write('\n');
        } catch (IOException ignored) {
            // Diagnostics must never take the game down.
        }
    }

    private static void sampleLoop() {
        long lastSnapshot = 0;
        while (true) {
            try {
                Thread.sleep(SAMPLE_MS);
                Runtime rt = Runtime.getRuntime();
                long used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                heapLine = "heap " + used + "/" + maxMb() + " MB";
                trimIfTight(used);
                boolean snapshot = System.currentTimeMillis() - lastSnapshot >= SNAPSHOT_MS;
                sampleThreads(snapshot);
                if (snapshot) {
                    lastSnapshot = System.currentTimeMillis();
                    append("--- " + heapLine + " busy: " + hotFrame);
                }
                // If the engine has stopped presenting frames, nothing else will
                // refresh the overlay, so do it from here.
                GameSurfaceView view = GameBridge.surfaceView;
                if (view != null) view.redrawIfStale();
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) {
                // Keep sampling whatever happens.
            }
        }
    }

    private static long lastTrimMs;

    /**
     * Safety valve: the server only trims its caches every ten minutes, far
     * too slow for a 512 MB heap. When the heap is nearly full, drop the
     * server's reloadable definition and chunk caches and collect.
     */
    private static void trimIfTight(long usedMb) {
        long now = System.currentTimeMillis();
        if (usedMb * 100 < maxMb() * 80 || now - lastTrimMs < 20000) return;
        lastTrimMs = now;
        try {
            com.rs.Launcher.cleanMemory(true);
            Runtime rt = Runtime.getRuntime();
            long after = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            note("trimmed caches: " + usedMb + " -> " + after + " MB");
        } catch (Throwable t) {
            note("trim failed: " + describe(t));
        }
    }

    /** Finds what the game's own threads are doing right now. */
    private static void sampleThreads(boolean writeDump) {
        String hot = null;
        int waiting = 0;
        int total = 0;
        StringBuilder dump = writeDump ? new StringBuilder() : null;
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            Thread t = e.getKey();
            StackTraceElement[] stack = e.getValue();
            if (t.getName().equals("RS2012-Diagnostics")) continue;
            StackTraceElement ours = null;
            for (StackTraceElement frame : stack) {
                if (frame.getClassName().startsWith("com.rs.") && !frame.getClassName().startsWith("com.rs.android.Diagnostics")) {
                    ours = frame;
                    break;
                }
            }
            if (ours == null) continue;
            total++;
            Thread.State state = t.getState();
            if (state == Thread.State.RUNNABLE) {
                if (hot == null) {
                    String cls = ours.getClassName();
                    hot = t.getName() + " in " + cls.substring(cls.lastIndexOf('.') + 1)
                            + "." + ours.getMethodName() + ":" + ours.getLineNumber();
                }
            } else {
                waiting++;
            }
            if (dump != null) {
                dump.append("  [").append(t.getName()).append(" ").append(state).append("]");
                for (int i = 0; i < Math.min(stack.length, 6); i++) dump.append("\n      ").append(stack[i]);
                dump.append('\n');
            }
        }
        hotFrame = hot != null ? clip(hot, 90)
                : "nothing running (" + waiting + " of " + total + " game threads waiting)";
        if (dump != null) append("thread dump:\n" + dump);
    }

    /** Copies a stream, remembering the last line and flagging errors. */
    private static final class LineTee extends OutputStream {
        private final PrintStream target;
        private final boolean isErr;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        LineTee(PrintStream target, boolean isErr) {
            this.target = target;
            this.isErr = isErr;
        }

        @Override
        public synchronized void write(int b) {
            target.write(b);
            if (b == '\n') flushLine();
            else buffer.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            target.write(b, off, len);
            for (int i = off; i < off + len; i++) {
                if (b[i] == '\n') flushLine();
                else buffer.write(b[i]);
            }
        }

        private void flushLine() {
            String line = clip(new String(buffer.toByteArray(), java.nio.charset.StandardCharsets.UTF_8), 90);
            buffer.reset();
            if (line.isEmpty()) return;
            lastServerLine = line;
            if (line.contains("OutOfMemory") || line.contains("SEVERE")
                    || (isErr && (line.contains("Exception") || line.contains("Error")))) {
                note((isErr ? "err: " : "log: ") + line);
            }
        }
    }
}
