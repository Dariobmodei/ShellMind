package io.github.shellmind;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 统一有界线程池与主线程调度器（v4.3.4）：
 * 替换高频弹窗刷新、网络探测、文件预览与图片压缩中的裸 {@code new Thread(...)}，
 * 避免弱网重试或连续弹窗操作引发无界线程堆积与低内存机型 OOM。
 */
public final class AppExecutors {

    public static final int IO_CORE_THREADS = 2;
    public static final int IO_MAX_THREADS = 4;
    public static final int IO_QUEUE_CAPACITY = 64;

    public static final int BG_CORE_THREADS = 1;
    public static final int BG_MAX_THREADS = 3;
    public static final int BG_QUEUE_CAPACITY = 32;

    private static final long KEEP_ALIVE_SECONDS = 30L;

    private static final ThreadPoolExecutor IO_POOL = createBoundedPool(
            "sm-io-", IO_CORE_THREADS, IO_MAX_THREADS, IO_QUEUE_CAPACITY);

    private static final ThreadPoolExecutor BG_POOL = createBoundedPool(
            "sm-bg-", BG_CORE_THREADS, BG_MAX_THREADS, BG_QUEUE_CAPACITY);

    private static volatile Handler mainHandler;

    private AppExecutors() {}

    private static ThreadPoolExecutor createBoundedPool(
            final String prefix,
            int corePoolSize,
            int maxPoolSize,
            int queueCapacity
    ) {
        final AtomicInteger seq = new AtomicInteger(1);
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, prefix + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /** 网络请求、磁盘缓存读写与电脑通道探测使用的有界 IO 线程池。 */
    public static ExecutorService io() {
        return IO_POOL;
    }

    /** 体检扫描、图片压缩等后台计算任务使用的有界后台线程池。 */
    public static ExecutorService background() {
        return BG_POOL;
    }

    public static void runIo(Runnable task) {
        if (task == null) return;
        IO_POOL.execute(task);
    }

    public static void runBackground(Runnable task) {
        if (task == null) return;
        BG_POOL.execute(task);
    }

    /** 主线程安全派发（在纯 JVM 单元测试环境无 Android Looper 时安全直接执行）。 */
    public static void postMain(Runnable task) {
        if (task == null) return;
        Handler h = resolveMainHandler();
        if (h == null) {
            task.run();
            return;
        }
        try {
            Looper mainLooper = h.getLooper();
            if (mainLooper != null && Looper.myLooper() == mainLooper) {
                task.run();
                return;
            }
            if (!h.post(task)) {
                task.run();
            }
        } catch (Throwable ignored) {
            task.run();
        }
    }

    private static Handler resolveMainHandler() {
        Handler cached = mainHandler;
        if (cached != null) return cached;
        synchronized (AppExecutors.class) {
            if (mainHandler == null) {
                try {
                    Looper looper = Looper.getMainLooper();
                    if (looper != null) {
                        mainHandler = new Handler(looper);
                    }
                } catch (Throwable ignored) {
                    return null;
                }
            }
            return mainHandler;
        }
    }
}
