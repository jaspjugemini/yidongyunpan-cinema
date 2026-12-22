package com.musejasp.yunplayer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 封面生成专用优先级队列：任务优先级在每次取任务时现算
 * （0=当前可见，1=临近可见，2=其余），滚动后新可见区的任务
 * 自然插队、已滚走的任务自动降级，不需要重排队列。
 * 低优先级（2）并发有上限，不抢打开内容/可见封面的带宽与连接；
 * 可见任务不受此限。按 key 去重（排队中/运行中不重复提交）。
 */
public class PriorityTasks {
    public interface Priority {
        int get();
    }

    private static class Task {
        String key;
        Priority priority;
        Runnable runnable;
        long seq;
        boolean startedLow;
    }

    private final int lowPriorityCap;
    private final List<Task> queue = new ArrayList<>();
    private final Set<String> activeKeys = new HashSet<>();
    private final Set<String> boostedKeys = new HashSet<>();
    private int runningLow = 0;
    private long nextSeq = 0;

    public PriorityTasks(int workers, int lowPriorityCap, String name) {
        this.lowPriorityCap = Math.max(1, lowPriorityCap);
        for (int i = 0; i < workers; i++) {
            Thread t = new Thread(this::workerLoop, name + "-" + i);
            t.setDaemon(true);
            t.start();
        }
    }

    /** @return true 已入队；false 同 key 已在排队/运行，忽略重复提交 */
    public synchronized boolean submit(String key, Priority priority,
                                       Runnable runnable) {
        if (!activeKeys.add(key)) return false;
        Task task = new Task();
        task.key = key;
        task.priority = priority;
        task.runnable = runnable;
        task.seq = nextSeq++;
        queue.add(task);
        notifyAll();
        return true;
    }

    /** 手动触发（如长按重截封面）时把已排队任务提到最高优先级。 */
    public synchronized void boost(String key) {
        boostedKeys.add(key);
        notifyAll();
    }

    public synchronized boolean isActive(String key) {
        return activeKeys.contains(key);
    }

    public synchronized int pendingCount() {
        return queue.size();
    }

    private void workerLoop() {
        while (true) {
            Task task;
            synchronized (this) {
                while (true) {
                    task = pickLocked();
                    if (task != null) break;
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                queue.remove(task);
                task.startedLow = task.priority.get() >= 2;
                if (task.startedLow) runningLow++;
            }
            try {
                task.runnable.run();
            } catch (Throwable ignored) {
                // 任务内部自己处理失败与退避，队列不能被单个任务打死
            } finally {
                synchronized (this) {
                    if (task.startedLow && runningLow > 0) {
                        runningLow--;
                    }
                    activeKeys.remove(task.key);
                    boostedKeys.remove(task.key);
                    notifyAll();
                }
            }
        }
    }

    /**
     * 现算所有排队任务的优先级，取最小者（同级先到先得）。
     * 只有低优先级任务且低优先级并发已满时返回 null 让 worker 等待，
     * 期间有可见任务提交会 notify 唤醒重新挑选。
     */
    private Task pickLocked() {
        Task best = null;
        int bestPriority = Integer.MAX_VALUE;
        for (Task task : queue) {
            int p = boostedKeys.contains(task.key)
                    ? 0 : task.priority.get();
            if (p < bestPriority
                    || (p == bestPriority && best != null
                            && task.seq < best.seq)) {
                best = task;
                bestPriority = p;
            }
        }
        if (best == null) return null;
        if (bestPriority >= 2 && runningLow >= lowPriorityCap) return null;
        return best;
    }
}
