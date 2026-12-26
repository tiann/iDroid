# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the Files provider's native lock against actual Linux file descriptions."""
import ctypes
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and shutil.which("javac"),
                     "requires Linux, a compiler and JNI headers")
class DocumentWriterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        source = Path(__file__).resolve().parents[2] / "app/jni/document.c"
        headers = Path(shutil.which("javac")).resolve().parents[1] / "include"
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.work = Path(work.name)
        library = cls.work / "libidroiddocument.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror",
                        "-I", headers, "-I", headers / "linux", source, "-o", library], check=True)
        cls.lock = ctypes.CDLL(str(library)).Java_dev_idroid_panel_DocumentWriter_tryLock
        cls.lock.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int, ctypes.c_ubyte]
        cls.lock.restype = ctypes.c_ubyte

    def test_last_close(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "marker"
            path.write_bytes(b"before")
            with path.open("r+b") as original, \
                    open(f"/proc/self/fd/{original.fileno()}", "r+b") as probe, \
                    os.fdopen(os.dup(original.fileno()), "r+b") as duplicate:
                self.assertTrue(self.lock(None, None, original.fileno(), False))
                original.close()
                path.rename(path.with_suffix(".old"))
                path.write_bytes(b"replacement")
                self.assertFalse(self.lock(None, None, probe.fileno(), True))
                os.ftruncate(duplicate.fileno(), 3)
                self.assertEqual(path.with_suffix(".old").read_bytes(), b"bef")
                self.assertEqual(path.read_bytes(), b"replacement")
                duplicate.close()
                self.assertTrue(self.lock(None, None, probe.fileno(), True))

    def test_other_writer_and_failed_open(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "note"
            path.write_bytes(b"abc")
            with path.open("ab") as first, path.open("ab") as second, path.open("ab") as probe:
                self.assertTrue(self.lock(None, None, first.fileno(), False))
                self.assertTrue(self.lock(None, None, second.fileno(), False))
                first.close()
                self.assertFalse(self.lock(None, None, probe.fileno(), True))
                second.write(b"d")
                second.close()
                self.assertTrue(self.lock(None, None, probe.fileno(), True))
                with path.open("r+b") as blocked:
                    self.assertFalse(self.lock(None, None, blocked.fileno(), False))
                self.assertEqual(path.read_bytes(), b"abcd")

    def test_many_saves_behind_one_editor(self):
        """Use real descriptors and JNI, with a manual queue for Android's close callbacks."""
        files = {
            "android/os/Looper.java": """package android.os;
                public class Looper { public static Looper getMainLooper() { return new Looper(); } }""",
            "android/os/Handler.java": """package android.os;
                public class Handler {
                    public static final java.util.Queue<Runnable> queue = new java.util.ArrayDeque<>();
                    public Handler(Looper looper) {}
                    public boolean postDelayed(Runnable task, long delay) { return queue.add(task); }
                }""",
            "android/system/ErrnoException.java": """package android.system;
                public class ErrnoException extends Exception {}""",
            "android/system/StructStat.java": """package android.system;
                public class StructStat { public long st_dev, st_ino; }""",
            "android/system/Os.java": """package android.system;
                import java.io.*;
                import java.nio.file.*;
                public class Os {
                    public static int number(FileDescriptor f) {
                        try {
                            java.lang.reflect.Field field = FileDescriptor.class.getDeclaredField("fd");
                            field.setAccessible(true);
                            return field.getInt(f);
                        } catch (Exception e) { throw new AssertionError(e); }
                    }
                    public static StructStat fstat(FileDescriptor f) throws IOException {
                        Path p = Paths.get("/proc/self/fd/" + number(f));
                        StructStat st = new StructStat();
                        st.st_dev = (long)Files.getAttribute(p, "unix:dev");
                        st.st_ino = (long)Files.getAttribute(p, "unix:ino");
                        return st;
                    }
                    public static void ftruncate(FileDescriptor f, long n) throws ErrnoException {
                        throw new AssertionError("unexpected truncation");
                    }
                }""",
            "android/os/ParcelFileDescriptor.java": """package android.os;
                import java.io.*;
                public class ParcelFileDescriptor implements Closeable {
                    public static final int MODE_WRITE_ONLY = 1, MODE_TRUNCATE = 2;
                    public interface OnCloseListener { void onClose(IOException error); }
                    public static int probes;
                    private RandomAccessFile file;
                    private OnCloseListener callback;
                    public static ParcelFileDescriptor open(File f, int mode) throws IOException {
                        return open(f, mode, null, null);
                    }
                    public static ParcelFileDescriptor open(File f, int mode, Handler h, OnCloseListener c)
                            throws IOException {
                        ParcelFileDescriptor out = new ParcelFileDescriptor();
                        out.file = new RandomAccessFile(f, "rw");
                        out.callback = c;
                        if (c == null) probes++;
                        return out;
                    }
                    public FileDescriptor getFileDescriptor() throws IOException { return file.getFD(); }
                    public int getFd() {
                        try { return android.system.Os.number(file.getFD()); }
                        catch (IOException e) { throw new AssertionError(e); }
                    }
                    public void close() throws IOException {
                        file.close();
                        if (callback == null) probes--;
                        else callback.onClose(null);
                    }
                }""",
            "dev/idroid/panel/ManySaves.java": """package dev.idroid.panel;
                import android.os.*;
                import java.io.*;
                import java.nio.file.*;
                public class ManySaves {
                    static int finishes;
                    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
                    public static void main(String[] args) throws Exception {
                        File note = Files.createFile(Paths.get(args[0], "note")).toFile();
                        File link = Files.createLink(note.toPath().resolveSibling("alias"), note.toPath()).toFile();
                        Runnable done = () -> finishes++;
                        try (ParcelFileDescriptor held = DocumentWriter.open(note, 1, done)) {
                            for (int i = 0; i < 128; i++) {
                                DocumentWriter.open(i % 2 == 0 ? note : link, 1, done).close();
                                check(Handler.queue.size() == 1 && ParcelFileDescriptor.probes == 2);
                                Handler.queue.remove().run();
                                check(finishes == i && Handler.queue.size() == 1);
                            }
                        }
                        check(finishes == 128 && ParcelFileDescriptor.probes == 1);
                        Handler.queue.remove().run();
                        check(finishes == 129 && Handler.queue.isEmpty() && ParcelFileDescriptor.probes == 0);
                        DocumentWriter.open(note, 1, done).close();
                        check(finishes == 130 && ParcelFileDescriptor.probes == 0);
                    }
                }""",
        }
        for name, contents in files.items():
            path = self.work / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(contents, encoding="utf-8")
        source = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel/DocumentWriter.java"
        subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-d", self.work, source, *files],
                       cwd=self.work, check=True, timeout=60)
        subprocess.run(["java", "--add-opens=java.base/java.io=ALL-UNNAMED", "-Djava.library.path=.",
                        "-cp", ".", "dev.idroid.panel.ManySaves", self.work], cwd=self.work, check=True, timeout=30)
