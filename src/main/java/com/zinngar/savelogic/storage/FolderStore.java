package com.zinngar.savelogic.storage;

import com.zinngar.savelogic.util.Progress;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Storage in a folder: a NAS share mounted on this computer, another drive, or a folder that a sync app (iCloud
 * Drive, Dropbox, OneDrive, Syncthing) keeps the same on every computer.
 * <p>
 * The folder itself is never created: if it is missing, the share probably isn't connected, and creating it would
 * put the saves on this computer's own disk instead.
 */
public final class FolderStore extends FileTreeStore {

    private final String folder;
    private final Path root;

    public FolderStore(String folder) {
        this.folder = folder == null ? "" : folder.trim();
        Path path = null;
        if (!this.folder.isEmpty()) {
            String expanded = this.folder.startsWith("~/") || this.folder.equals("~")
                    ? System.getProperty("user.home") + this.folder.substring(1) : this.folder;
            try {
                path = Path.of(expanded).toAbsolutePath().normalize();
            } catch (RuntimeException e) {
                path = null; // Not a valid path on this system; reported by checkRoot.
            }
        }
        this.root = path;
    }

    @Override
    public boolean isConfigured() {
        return !folder.isEmpty();
    }

    @Override
    public String where() {
        return "in your folder";
    }

    @Override
    protected String notConfiguredMessage() {
        return "Enter the folder to keep your saves in first.";
    }

    @Override
    protected void checkRoot() throws IOException {
        if (root == null) {
            throw new IOException(folder.isEmpty() ? notConfiguredMessage() : "\"" + folder + "\" isn't a valid folder path.");
        }
        if (!Files.isDirectory(root)) {
            throw new IOException("The folder " + root + " isn't there. If it's on a NAS or another drive, "
                    + "connect to it first.");
        }
        if (!Files.isWritable(root)) {
            throw new IOException("SaveLogic can't write to " + root + ". Check its permissions.");
        }
    }

    private Path resolve(String path) {
        return path.isEmpty() ? root : root.resolve(path);
    }

    @Override
    protected List<Entry> list(String dir) throws IOException {
        Path path = resolve(dir);
        List<Entry> entries = new ArrayList<>();
        if (!Files.isDirectory(path)) {
            return entries;
        }
        try (Stream<Path> list = Files.list(path)) {
            for (Path p : list.toList()) {
                try {
                    BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class);
                    entries.add(new Entry(p.getFileName().toString(), attrs.isDirectory(), attrs.size(),
                            attrs.lastModifiedTime().toInstant()));
                } catch (NoSuchFileException e) {
                    // Deleted while listing.
                }
            }
        }
        return entries;
    }

    @Override
    protected boolean exists(String path) {
        return Files.exists(resolve(path));
    }

    @Override
    protected void makeDir(String dir) throws IOException {
        Files.createDirectories(resolve(dir));
    }

    @Override
    protected InputStream read(String path) throws IOException {
        return Files.newInputStream(resolve(path));
    }

    @Override
    protected void write(String path, Path source, Progress progress) throws IOException {
        Path target = resolve(path);
        Path temp = target.resolveSibling(target.getFileName() + TEMP_SUFFIX);
        try (InputStream in = Files.newInputStream(source); OutputStream out = Files.newOutputStream(temp)) {
            byte[] buffer = new byte[1 << 16];
            long done = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                done += read;
                progress.bytes(done);
            }
        } catch (IOException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        replace(temp, target);
    }

    @Override
    protected void writeBytes(String path, byte[] data) throws IOException {
        Path target = resolve(path);
        Path temp = target.resolveSibling(target.getFileName() + TEMP_SUFFIX);
        Files.write(temp, data);
        replace(temp, target);
    }

    private static void replace(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); // Some network shares.
        }
    }

    @Override
    protected void delete(String path) throws IOException {
        Files.deleteIfExists(resolve(path));
    }
}
