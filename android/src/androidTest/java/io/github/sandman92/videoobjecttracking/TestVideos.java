package io.github.sandman92.videoobjecttracking;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import androidx.annotation.NonNull;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The tests' own {@code content://} video: a provider a test can keep from answering one caller,
 * as a provider that fetches its file first does, and can have refuse, as one does once the
 * app's access has ended.
 */
public class TestVideos extends ContentProvider {

    /** The file the provider's URI opens. */
    static volatile File file;
    /** Refuse every open. */
    static volatile boolean refuses;
    /** Released when the open {@link #hold} names has arrived and waits. */
    static final Semaphore waiting = new Semaphore(0);

    private static volatile String heldCaller;
    private static final AtomicInteger untilHeld = new AtomicInteger();
    private static volatile CountDownLatch gate = new CountDownLatch(0);

    static String uri(Context context) {
        return "content://" + context.getPackageName() + ".videos/video";
    }

    /**
     * Keep the {@code nth} open made from {@code caller} waiting until {@link #release}.
     * {@code caller} is a class of this package, or one of its methods as {@code Class.method}.
     */
    static void hold(String caller, int nth) {
        gate = new CountDownLatch(1);
        untilHeld.set(nth);
        heldCaller = caller;
    }

    static void release() {
        heldCaller = null;
        gate.countDown();
    }

    static void reset() {
        release();
        refuses = false;
        file = null;
        waiting.drainPermits();
    }

    private static boolean calledFrom(String caller) {
        int dot = caller.indexOf('.');
        String type = TestVideos.class.getPackage().getName() + "." + (dot < 0 ? caller : caller.substring(0, dot));
        String method = dot < 0 ? null : caller.substring(dot + 1);
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            // A lambda's frame is in a class whose name starts with the one that holds it.
            if (!frame.getClassName().startsWith(type)) continue;
            if (method == null || method.equals(frame.getMethodName())) return true;
        }
        return false;
    }

    @Override
    public ParcelFileDescriptor openFile(@NonNull Uri uri, @NonNull String mode) throws FileNotFoundException {
        String caller = heldCaller;
        CountDownLatch held = gate;
        if (caller != null && calledFrom(caller) && untilHeld.decrementAndGet() == 0) {
            waiting.release();
            try {
                held.await(120, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (refuses) throw new SecurityException("The tests' provider refuses to open its video");
        File served = file;
        if (served == null) throw new FileNotFoundException("The test serves no file");
        return ParcelFileDescriptor.open(served, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(@NonNull Uri uri) {
        return "video/mp4";
    }

    @Override
    public Cursor query(@NonNull Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(@NonNull Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(@NonNull Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(@NonNull Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
