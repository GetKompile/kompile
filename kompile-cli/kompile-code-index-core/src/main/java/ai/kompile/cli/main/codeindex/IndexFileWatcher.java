/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.codeindex;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Watches an indexed directory for file changes and triggers incremental
 * re-indexing. Uses {@link WatchService} to detect create/modify/delete
 * events with debouncing to coalesce rapid edits.
 *
 * <p>Usage:
 * <pre>
 *   IndexFileWatcher watcher = new IndexFileWatcher(rootDir, projectId, indexer, out);
 *   watcher.start();       // begins watching in a daemon thread
 *   // ... later ...
 *   watcher.stop();        // stops watching and cleans up
 * </pre>
 *
 * <p>The watcher debounces file change events: after detecting a change,
 * it waits for a quiet period (default 500ms) before triggering re-index.
 * This avoids re-indexing on every keystroke during active editing.</p>
 *
 * <p>Each pass re-indexes within the scope the index records at that moment
 * ({@link LocalCodeIndexer#refreshRecordedScope}), so an explicit scope change
 * from another process holds for the watcher's lifetime.</p>
 */
public class IndexFileWatcher {

    private static final long DEBOUNCE_MS = 500;
    private static final long MAX_COALESCE_MS = 5000;

    private final Path rootDir;
    private final String projectId;
    private final LocalCodeIndexer indexer;
    private final PrintStream out;
    private final SourceTreeFilter tree;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object changeLock = new Object();
    private final Set<String> changedFiles = ConcurrentHashMap.newKeySet();
    private final Map<WatchKey, Path> keyPathMap = new ConcurrentHashMap<>();

    private WatchService watchService;
    private Thread watchThread;
    private Thread debounceThread;
    private volatile long lastChangeTime = 0;
    private volatile long firstChangeTime = 0;
    private volatile boolean fullRefreshRequired = false;

    /**
     * Callback interface for index update events.
     */
    public interface WatchListener {
        /** Called when files are detected as changed (before re-index). */
        void onFilesChanged(Set<String> changedPaths);
        /** Called after successful incremental re-index. */
        void onIndexUpdated(LocalCodeIndexer.IndexResult result);
        /** Called on watch/index error. */
        void onError(String message, Exception e);
    }

    private volatile WatchListener listener;

    public IndexFileWatcher(Path rootDir, String projectId,
                            LocalCodeIndexer indexer, PrintStream out) {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.projectId = projectId;
        this.indexer = indexer;
        this.out = out;
        this.tree = new SourceTreeFilter(this.rootDir);
    }

    public void setListener(WatchListener listener) {
        this.listener = listener;
    }

    /**
     * Start watching for file changes. Non-blocking — runs in daemon threads.
     */
    public void start() throws IOException {
        if (running.getAndSet(true)) return; // already running

        watchService = FileSystems.getDefault().newWatchService();
        registerRecursive(rootDir);

        // Watch thread: polls WatchService for filesystem events
        watchThread = new Thread(this::watchLoop, "code-index-watcher-" + projectId);
        watchThread.setDaemon(true);
        watchThread.start();

        // Debounce thread: coalesces rapid changes before triggering re-index
        debounceThread = new Thread(this::debounceLoop, "code-index-debounce-" + projectId);
        debounceThread.setDaemon(true);
        debounceThread.start();

        out.println("Watching for changes: " + rootDir);
    }

    /**
     * Stop watching and clean up resources.
     */
    public void stop() {
        stop(true);
    }

    /** Idle retirement skips derived-index work; reactivation performs a fresh pass. */
    void stop(boolean flushPendingChanges) {
        if (!running.getAndSet(false)) return;

        if (watchThread != null) watchThread.interrupt();
        if (debounceThread != null) debounceThread.interrupt();
        try {
            if (watchService != null) watchService.close();
        } catch (IOException ignored) {}

        if (flushPendingChanges && !changedFiles.isEmpty()) {
            triggerIncrementalIndex();
        } else if (!flushPendingChanges) {
            changedFiles.clear();
        }
        keyPathMap.clear();

        out.println("Stopped watching: " + rootDir);
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Get files that have changed since the last re-index.
     */
    public Set<String> getPendingChanges() {
        synchronized (changeLock) {
            return Collections.unmodifiableSet(new HashSet<>(changedFiles));
        }
    }

    // -----------------------------------------------------------------------
    // Watch loop
    // -----------------------------------------------------------------------

    private void watchLoop() {
        while (running.get()) {
            WatchKey key;
            try {
                key = watchService.poll(1, TimeUnit.SECONDS);
            } catch (InterruptedException | ClosedWatchServiceException e) {
                break;
            }

            if (key == null) continue;

            Path dir = keyPathMap.get(key);
            if (dir == null) {
                key.reset();
                continue;
            }

            for (WatchEvent<?> event : key.pollEvents()) {
                WatchEvent.Kind<?> kind = event.kind();
                if (kind == StandardWatchEventKinds.OVERFLOW) {
                    synchronized (changeLock) {
                        fullRefreshRequired = true;
                        changedFiles.add(".");
                        long now = System.currentTimeMillis();
                        lastChangeTime = now;
                        if (firstChangeTime == 0) firstChangeTime = now;
                    }
                    continue;
                }

                @SuppressWarnings("unchecked")
                WatchEvent<Path> pathEvent = (WatchEvent<Path>) event;
                Path child = dir.resolve(pathEvent.context());

                if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(child)) {
                    // New directory — register it for watching (registration skips ignored trees)
                    try {
                        registerRecursive(child);
                    } catch (IOException ignored) {}
                    if (!tree.skipsDirectory(child)) {
                        synchronized (changeLock) {
                            fullRefreshRequired = true;
                            changedFiles.add(rootDir.relativize(child).toString());
                            long now = System.currentTimeMillis();
                            lastChangeTime = now;
                            if (firstChangeTime == 0) firstChangeTime = now;
                        }
                    }
                    continue;
                }

                // Track the changed file (relative to root)
                if (startsRefresh(kind, child)) {
                    try {
                        String relPath = rootDir.relativize(child).toString();
                        boolean deletedDirectoryCandidate = kind == StandardWatchEventKinds.ENTRY_DELETE
                                && child.getFileName() != null
                                && child.getFileName().toString().indexOf('.') < 0;
                        synchronized (changeLock) {
                            if (deletedDirectoryCandidate) fullRefreshRequired = true;
                            changedFiles.add(relPath);
                            long now = System.currentTimeMillis();
                            lastChangeTime = now;
                            if (firstChangeTime == 0) firstChangeTime = now;
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Path not relative to root — skip
                    }
                }
            }

            boolean valid = key.reset();
            if (!valid) {
                keyPathMap.remove(key);
            }
        }
    }

    /**
     * Only a change the index can see starts a pass. Build output written under watched
     * directories (object files, logs, class files) used to start a full-scope refresh every
     * few seconds for as long as a build ran. A deleted name without an extension may have
     * been a directory of sources, so it still counts.
     */
    static boolean startsRefresh(WatchEvent.Kind<?> kind, Path child) {
        if (kind == StandardWatchEventKinds.ENTRY_DELETE) {
            Path name = child.getFileName();
            return SourceTreeFilter.indexesFile(child)
                    || (name != null && name.toString().indexOf('.') < 0);
        }
        return SourceTreeFilter.indexesFile(child) && Files.isRegularFile(child);
    }

    // -----------------------------------------------------------------------
    // Debounce loop
    // -----------------------------------------------------------------------

    private void debounceLoop() {
        while (running.get()) {
            try {
                Thread.sleep(100); // Check every 100ms
            } catch (InterruptedException e) {
                break;
            }

            long sinceLast;
            long sinceFirst;
            synchronized (changeLock) {
                if (changedFiles.isEmpty() || lastChangeTime == 0) continue;
                long now = System.currentTimeMillis();
                sinceLast = now - lastChangeTime;
                sinceFirst = now - firstChangeTime;
            }

            // Trigger if: quiet for DEBOUNCE_MS, or changes coalescing > MAX_COALESCE_MS
            if (sinceLast >= DEBOUNCE_MS || sinceFirst >= MAX_COALESCE_MS) {
                triggerIncrementalIndex();
            }
        }
    }

    private void triggerIncrementalIndex() {
        Set<String> pending;
        boolean doFullRefresh;
        synchronized (changeLock) {
            pending = new HashSet<>(changedFiles);
            changedFiles.clear();
            lastChangeTime = 0;
            firstChangeTime = 0;
            doFullRefresh = fullRefreshRequired;
            fullRefreshRequired = false;
        }

        if (pending.isEmpty()) return;

        WatchListener l = listener;
        if (l != null) l.onFilesChanged(pending);

        try {
            PrintStream silent = new PrintStream(OutputStream.nullOutputStream());
            LocalCodeIndexer.IndexResult result;
            if (doFullRefresh) {
                result = indexer.refreshRecordedScope(rootDir, projectId, silent);
            } else {
                List<Path> paths = new ArrayList<>(pending.size());
                for (String rel : pending) {
                    paths.add(rootDir.resolve(rel));
                }
                result = indexer.indexChangedFiles(rootDir, projectId, paths, silent);
            }
            if (l != null) l.onIndexUpdated(result);
            out.println("[watch] Re-indexed " + pending.size() + " changed file(s), " +
                    result.entitiesFound() + " entities total");
        } catch (IOException e) {
            if (isLockContention(e)) {
                // Another session holds project.lock; keep pending paths so the next debounce tick retries.
                synchronized (changeLock) {
                    changedFiles.addAll(pending);
                    if (doFullRefresh) fullRefreshRequired = true;
                    long now = System.currentTimeMillis();
                    lastChangeTime = now;
                    if (firstChangeTime == 0) firstChangeTime = now;
                }
            }
            if (l != null) l.onError("Re-index failed", e);
            out.println("[watch] Re-index error: " + e.getMessage());
        }
    }

    private static boolean isLockContention(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("Index is locked by another process")
                    || msg.contains("Index is locked by another thread"))) {
                return true;
            }
        }
        return false;
    }

    // -----------------------------------------------------------------------
    // Directory registration
    // -----------------------------------------------------------------------

    private void registerRecursive(Path start) throws IOException {
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                // Same pruning as the index walk, nested .gitignore files included: watching
                // trees the index skips cost ~100k inotify watches on a large native checkout.
                if (tree.skipsDirectory(dir)) return FileVisitResult.SKIP_SUBTREE;
                try {
                    WatchKey key = dir.register(watchService,
                            StandardWatchEventKinds.ENTRY_CREATE,
                            StandardWatchEventKinds.ENTRY_MODIFY,
                            StandardWatchEventKinds.ENTRY_DELETE);
                    keyPathMap.put(key, dir);
                } catch (IOException ignored) {}
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
