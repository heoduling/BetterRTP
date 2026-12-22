package me.SuperRonanCraft.BetterRTP.references.database;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A single ordered writer for the two tables in database.db. No live player or world is queued. */
public final class CooldownStore {
    public record Change(UUID request, UUID id, int count, long time, String world, Long date) {}

    private static final int LIMIT = 4096;
    private final ArrayDeque<Change> queue = new ArrayDeque<>();
    private final Map<UUID, ArrayDeque<Change>> pending = new HashMap<>();
    private final Object ownership = new Object();
    private volatile boolean closing, ready;
    private volatile long deadline = Long.MAX_VALUE;
    private boolean scheduled;
    private FileChannel lease;
    private Path folder;
    private Logger logger;
    private DatabaseCooldowns db;

    // DatabaseHandler calls this only from asynchronous initialization. A new class loader
    // must not load stale state while the old writer is still finishing a hot unload.
    public boolean open(Path folder, DatabaseCooldowns db, Logger logger) {
        synchronized (ownership) {
            if (closing) return false;
            if (ready) return true;
            this.folder = folder;
            this.logger = logger;
            this.db = db;
            try {
                Files.createDirectories(folder);
                lease = FileChannel.open(folder.resolve("cooldown-writer.lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (!closing && System.nanoTime() < until) {
                    try {
                        if (lease.tryLock() != null) {
                            ready = true;
                            return true;
                        }
                    } catch (OverlappingFileLockException busy) {
                        // Another instance in this JVM is draining its accepted writes.
                    }
                    Thread.sleep(25);
                }
                if (!closing) logger.severe("Previous BetterRTP cooldown writer is still active; reload after it exits");
            } catch (IOException ex) {
                logger.log(Level.SEVERE, "Cannot open BetterRTP cooldown writer", ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            releaseLease();
            return false;
        }
    }

    public boolean ready() {
        return ready && !closing;
    }

    public synchronized boolean idle() {
        return queue.isEmpty();
    }

    public synchronized List<Change> snapshot(UUID id) {
        var changes = pending.get(id);
        return changes == null ? List.of() : List.copyOf(changes);
    }

    // Only the in-memory handoff is locked. No database, file or scheduler calls under this lock.
    public synchronized boolean enqueue(Change change) {
        if (!ready() || queue.size() >= LIMIT) throw new IllegalStateException("Cooldown queue unavailable: " + change);
        pending.computeIfAbsent(change.id(), ignored -> new ArrayDeque<>()).addLast(change);
        queue.addLast(change);
        if (scheduled) return false;
        scheduled = true;
        return true;
    }

    private synchronized List<Change> batch(int size) {
        if (queue.isEmpty()) scheduled = false;
        List<Change> copy = new ArrayList<>(Math.min(queue.size(), size));
        for (Change change : queue) {
            copy.add(change);
            if (copy.size() == size) break;
        }
        return copy;
    }

    private synchronized void acknowledge(List<Change> batch) {
        for (Change change : batch) {
            queue.removeFirst();
            var changes = pending.get(change.id());
            changes.removeFirst();
            if (changes.isEmpty()) pending.remove(change.id());
        }
    }

    // Called by the async scheduler or the independent shutdown thread, never a tick thread.
    public void drain() {
        synchronized (ownership) {
            if (!ready) return;
            int failures = 0;
            while (true) {
                List<Change> changes = batch(failures == 0 ? 64 : 1);
                if (changes.isEmpty()) return;
                if (closing && System.nanoTime() >= deadline) {
                    recover(batch(LIMIT), "shutdown deadline");
                    return;
                }
                try {
                    db.commit(changes);
                    acknowledge(changes);
                    failures = 0;
                } catch (SQLException | RuntimeException | LinkageError error) {
                    if (++failures == 1) logger.log(Level.WARNING,
                            "Retrying cooldown transaction starting at " + changes.get(0).request(), error);
                    if (!closing && failures >= 8) {
                        recover(changes, error.toString());
                        failures = 0;
                    } else {
                        try { Thread.sleep(Math.min(200L, 40L * failures)); }
                        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    }
                }
            }
        }
    }

    // Absolute snapshots, including explicit removals. Never replay an old reset over newer data automatically.
    private void recover(List<Change> changes, String reason) {
        Path target = folder.resolve("cooldown-recovery-" + changes.get(0).request() + ".txt");
        try (var out = Files.newBufferedWriter(target, StandardOpenOption.CREATE_NEW)) {
            for (Change change : changes) {
                out.write(change.toString());
                out.newLine();
            }
        } catch (IOException ex) {
            logger.log(Level.SEVERE, "Cannot create cooldown recovery file", ex);
            for (Change change : changes) logger.severe("Manual cooldown recovery required: " + change);
        }
        logger.severe("Cooldown write failed (" + reason + "); reconcile " + changes.size()
                + " change(s) with " + target + " or the server log");
        acknowledge(changes);
    }

    public synchronized void close() {
        if (closing) return;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        closing = true;
        // System.exit does not wait for non-daemon threads. Only the JVM exit hook
        // waits for the finisher, never onDisable or a player/region/global tick.
        CountDownLatch finished = new CountDownLatch(1);
        Thread hook = new Thread(() -> {
            try { finished.await(4, TimeUnit.SECONDS); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        }, "BetterRTP-cooldown-exit");
        if (!queue.isEmpty()) {
            try { Runtime.getRuntime().addShutdownHook(hook); }
            catch (IllegalStateException shutdownInProgress) {
                logger.warning("JVM shutdown already in progress; attempting cooldown drain");
            }
        }
        Thread finisher = new Thread(() -> {
            try {
                synchronized (ownership) {
                    try { drain(); }
                    finally { releaseLease(); }
                }
            } finally {
                finished.countDown();
                try { Runtime.getRuntime().removeShutdownHook(hook); }
                catch (IllegalStateException shutdownInProgress) { /* hook has been released */ }
            }
        }, "BetterRTP-cooldown-close");
        finisher.setDaemon(false);
        finisher.start();
    }

    private void releaseLease() {
        ready = false;
        if (lease != null) {
            try { lease.close(); }
            catch (IOException ex) { logger.log(Level.WARNING, "Cannot release cooldown writer", ex); }
            lease = null;
        }
    }
}
