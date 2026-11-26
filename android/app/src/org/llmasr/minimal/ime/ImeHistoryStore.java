package org.llmasr.minimal.ime;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Process-singleton, private text store. Bounded async commands; no transcript diagnostics or main-thread IO. */
public final class ImeHistoryStore {
    public static final int LIMIT = 50;
    public static final int MAX_TEXT_BYTES = 32768;
    private static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAGIC = 0x494d4548;
    public interface Callback { void complete(Snapshot snapshot); }
    public enum Failure { NONE, READ, WRITE, VALIDATION, CONFLICT }
    /** Platform identity must reject non-regular files and multiple hard links without following links.
     * Atomic replacement is same-directory only, with no delete/copy fallback. All calls run on IO owner. */
    public interface FileAccess {
        /** Only a definite absent leaf is empty; access/metadata failures must propagate. */
        default boolean exists(Path path) throws IOException {
            try { Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); return true; }
            catch (NoSuchFileException missing) { return false; }
        }
        String identity(Path path) throws IOException;
        void replace(Path temporary, Path target) throws IOException;
    }
    private static final FileAccess HOST_FILES = new FileAccess() {
        public String identity(Path path) throws IOException {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object links = Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.fileKey() == null || !(links instanceof Number) ||
                ((Number) links).longValue() != 1 || attrs.size() > MAX_FILE_BYTES) throw new IOException();
            return attrs.fileKey() + ":" + attrs.size() + ":" + attrs.lastModifiedTime() + ":" + attrs.creationTime();
        }
        public void replace(Path temporary, Path target) throws IOException {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    };
    public static final class Snapshot {
        public final List<ImeHistory> records;
        public final boolean available;
        public final Failure failure;
        Snapshot(List<ImeHistory> records, boolean available, Failure failure) {
            this.records = Collections.unmodifiableList(new ArrayList<>(records));
            this.available = available;
            this.failure = failure;
        }
    }
    private final Supplier<File> directory;
    private final FileAccess files;
    private Failure failure = Failure.NONE;
    private String fileIdentity;
    private final ThreadPoolExecutor io;
    private final List<ImeHistory> records = new ArrayList<>();
    private boolean loaded;
    private boolean available = true;
    private Path file;

    public ImeHistoryStore(Supplier<File> directory) { this(directory, HOST_FILES); }
    public ImeHistoryStore(Supplier<File> directory, FileAccess files) {
        this.directory = Objects.requireNonNull(directory);
        this.files = Objects.requireNonNull(files);
        io = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), r -> {
            Thread t = new Thread(r, "ime-history-io"); t.setDaemon(true); return t;
        }, new ThreadPoolExecutor.AbortPolicy());
    }
    /** False means bounded admission rejected; caller never retries or blocks UI. */
    public boolean append(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_TEXT_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) return false;
        ImeHistory entry = new ImeHistory(UUID.randomUUID().toString(), System.currentTimeMillis(), text);
        return submit(() -> {
            load(); if (!available) return;
            records.add(0, entry);
            while (records.size() > LIMIT) records.remove(records.size() - 1);
            save();
        });
    }
    public boolean snapshot(Callback callback) {
        Objects.requireNonNull(callback);
        return submit(() -> { load(); complete(callback); });
    }
    public boolean delete(String id, Callback callback) {
        return mutate(() -> records.removeIf(r -> r.id.equals(id)), callback);
    }
    public boolean clear(Callback callback) { return mutate(records::clear, callback); }
    /** Compare the verified original record on the sole IO owner. Same v1 ID/time/order;
     * validation/conflict never rewrites authority or poisons otherwise readable history. */
    public boolean update(ImeHistory original, String text, Callback callback) {
        Objects.requireNonNull(callback);
        return submit(() -> {
            load();
            if (!available) { complete(callback); return; }
            if (original == null || !validText(text)) { complete(callback, Failure.VALIDATION); return; }
            int index = -1;
            for (int n = 0; n < records.size(); n++) {
                ImeHistory current = records.get(n);
                if (current.id.equals(original.id) && current.createdAt == original.createdAt &&
                        current.originalText.equals(original.originalText) && original.schemaVersion == ImeHistory.SCHEMA_VERSION) {
                    index = n; break;
                }
            }
            if (index < 0) { complete(callback, Failure.CONFLICT); return; }
            if (!records.get(index).originalText.equals(text)) {
                records.set(index, new ImeHistory(original.id, original.createdAt, text));
                save();
            }
            complete(callback);
        });
    }
    public static boolean validText(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_TEXT_BYTES) return false;
        try {
            return StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text)).remaining() <= MAX_TEXT_BYTES;
        } catch (CharacterCodingException invalid) { return false; }
    }
    private boolean mutate(Runnable action, Callback callback) {
        Objects.requireNonNull(callback);
        return submit(() -> {
            load();
            if (available) { action.run(); save(); }
            complete(callback);
        });
    }
    private void complete(Callback callback) { complete(callback, failure); }
    private void complete(Callback callback, Failure result) {
        try { callback.complete(new Snapshot(records, available, result)); }
        catch (RuntimeException ignored) { /* Presentation cannot terminate or poison the IO worker. */ }
    }
    private boolean submit(Runnable action) {
        try { io.execute(action); return true; }
        catch (RejectedExecutionException rejected) { return false; }
    }
    private boolean exists(Path path) throws IOException {
        try { return files.exists(path); }
        catch (NoSuchFileException missing) { return false; }
    }
    private void load() {
        if (loaded) return;
        loaded = true;
        try {
            File root = directory.get();
            if (root == null) throw new IOException();
            file = root.toPath().resolve("ime-history-v1.bin");
            recoverTemporaryFiles(root.toPath());
            if (!exists(file)) return;
            fileIdentity = files.identity(file);
            List<ImeHistory> decoded = new ArrayList<>();
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                if (in.readInt() != MAGIC || in.readInt() != ImeHistory.SCHEMA_VERSION) throw new IOException();
                int count = in.readInt();
                if (count < 0 || count > LIMIT) throw new IOException();
                Set<String> ids = new HashSet<>();
                for (int n = 0; n < count; n++) {
                    if (in.readInt() != ImeHistory.SCHEMA_VERSION) throw new IOException();
                    String id = readText(in, 64);
                    long createdAt = in.readLong();
                    String text = readText(in, MAX_TEXT_BYTES);
                    if (!UUID.fromString(id).toString().equals(id) || !ids.add(id) || createdAt < 0 || text.isEmpty()) throw new IOException();
                    decoded.add(new ImeHistory(id, createdAt, text));
                }
                if (in.read() != -1) throw new IOException();
            }
            if (!Objects.equals(fileIdentity, files.identity(file))) throw new IOException();
            records.addAll(decoded);
        } catch (IOException | RuntimeException failure) { records.clear(); available = false; this.failure = Failure.READ; }
    }
    /** Sole IO owner; inspect a bounded flat private directory before deleting any known orphan.
     * Never follow links, recurse, promote temp content, or remove the authoritative binary. */
    private void recoverTemporaryFiles(Path root) throws IOException {
        if (!exists(root)) return;
        if (!Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) throw new IOException();
        Map<Path, String> orphans = new LinkedHashMap<>();
        int entries = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path entry : stream) {
                if (++entries > 128) throw new IOException();
                String name = entry.getFileName().toString();
                if (name.equals("ime-history-v1.bin")) continue;
                if (!name.matches("ime-history-[0-9]{1,20}\\.tmp")) throw new IOException();
                if (orphans.size() == 64) throw new IOException();
                orphans.put(entry, files.identity(entry));
            }
        }
        for (Map.Entry<Path, String> orphan : orphans.entrySet()) {
            if (!Objects.equals(orphan.getValue(), files.identity(orphan.getKey()))) throw new IOException();
            Files.delete(orphan.getKey());
        }
    }
    private static String readText(DataInputStream in, int limit) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > limit) throw new IOException();
        byte[] bytes = new byte[size]; in.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }
    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
    }
    private void save() {
        Path temporary = null;
        try {
            Files.createDirectories(file.getParent());
            if (!Files.readAttributes(file.getParent(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) throw new IOException();
            temporary = Files.createTempFile(file.getParent(), "ime-history-", ".tmp");
            try (FileOutputStream stream = new FileOutputStream(temporary.toFile());
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream))) {
                out.writeInt(MAGIC); out.writeInt(ImeHistory.SCHEMA_VERSION); out.writeInt(records.size());
                for (ImeHistory r : records) {
                    out.writeInt(r.schemaVersion); writeText(out, r.id); out.writeLong(r.createdAt); writeText(out, r.originalText);
                }
                out.flush(); stream.getFD().sync();
            }
            // Recheck the authoritative file before replacing: unknown/link/swapped bytes are not ours to erase.
            String current = exists(file) ? files.identity(file) : null;
            if (!Objects.equals(fileIdentity, current)) throw new IOException();
            files.identity(temporary);
            files.replace(temporary, file);
            fileIdentity = files.identity(file);
        } catch (IOException | RuntimeException failure) {
            // Unknown prior bytes remain untouched. Stop future mutation rather than blindly overwrite.
            available = false; records.clear(); this.failure = Failure.WRITE;
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { /* Private orphan contains text only. */ }
        }
    }
}
