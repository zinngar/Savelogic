package com.zinngar.savelogic.storage;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchChangedHostKeyException;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;
import com.jcraft.jsch.SftpProgressMonitor;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;
import com.zinngar.savelogic.util.Progress;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Vector;

/**
 * Storage on an SFTP server, such as a NAS with SSH turned on. Set up with a URL like
 * {@code sftp://user@nas.local/volume1/minecraft} (port 22 unless given, as in {@code sftp://user@host:2222/path};
 * a path starting with {@code /~/} is inside the user's home folder) and a password. Without a password, the
 * computer's own SSH keys in {@code ~/.ssh} are tried.
 * <p>
 * The server's identity (its host key) is remembered the first time SaveLogic connects. If it later changes, SaveLogic
 * refuses to connect, because another machine could be pretending to be the server.
 */
public final class SftpStore extends FileTreeStore {

    private static final int TIMEOUT_MS = 20_000;
    /** One connection per server and account, shared by every SftpStore; each operation opens its own channel on it. */
    private static final Map<String, Session> SESSIONS = new HashMap<>();
    /**
     * One channel per connection for quick steps (listing, small files, renames), which would otherwise each pay for
     * opening a channel. Used by one thread at a time; uploads and downloads get channels of their own.
     */
    private static final Map<String, ChannelSftp> SHARED = new HashMap<>();
    private static final Map<String, Object> LOCKS = new HashMap<>();

    private final String url;
    private final String user;
    private final String host;
    private final int port;
    /** The folder on the server, without a trailing slash; relative paths are inside the user's home folder. */
    private final String root;
    private final String password;
    private final Path knownHosts;

    /** knownHosts is where server identities are remembered. */
    public SftpStore(String url, String password, Path knownHosts) {
        this.url = url == null ? "" : url.trim();
        this.password = password == null ? "" : password;
        this.knownHosts = knownHosts;
        String u = "", h = "", r = "";
        int p = 22;
        if (!this.url.isEmpty()) {
            try {
                URI uri = URI.create(this.url.contains("://") ? this.url : "sftp://" + this.url);
                if (uri.getHost() != null) {
                    h = uri.getHost();
                    u = uri.getUserInfo() == null ? "" : uri.getUserInfo();
                    p = uri.getPort() > 0 ? uri.getPort() : 22;
                    String path = uri.getPath() == null ? "" : uri.getPath();
                    if (path.equals("/~") || path.startsWith("/~/")) {
                        path = path.substring(Math.min(path.length(), 3)); // Inside the home folder.
                    }
                    r = path.replaceAll("/+$", "");
                }
            } catch (IllegalArgumentException e) {
                h = ""; // Reported as not configured.
            }
        }
        this.user = u;
        this.host = h;
        this.port = p;
        this.root = r;
    }

    @Override
    public boolean isConfigured() {
        return !host.isEmpty() && !user.isEmpty();
    }

    @Override
    public String where() {
        return "on the SFTP server";
    }

    @Override
    protected String notConfiguredMessage() {
        return url.isEmpty() ? "Enter the server's address first, like sftp://user@nas.local/minecraft."
                : "Couldn't read \"" + url + "\". Use the form sftp://user@nas.local/minecraft.";
    }

    // --- Connection ---

    private String sessionKey() {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(password.getBytes(StandardCharsets.UTF_8));
            return user + "@" + host + ":" + port + "#" + HexFormat.of().formatHex(hash, 0, 8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Session session() throws IOException {
        if (!isConfigured()) {
            throw new IOException(notConfiguredMessage());
        }
        synchronized (SESSIONS) {
            Session session = SESSIONS.get(sessionKey());
            if (session != null && session.isConnected()) {
                return session;
            }
            try {
                JSch jsch = new JSch();
                jsch.setHostKeyRepository(new RememberedHostKeys(knownHosts));
                addOwnKeys(jsch);
                session = jsch.getSession(user, host, port);
                if (!password.isEmpty()) {
                    session.setPassword(password);
                }
                // Unknown servers are remembered by RememberedHostKeys; "yes" makes a changed key fail.
                session.setConfig("StrictHostKeyChecking", "yes");
                session.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password");
                session.setUserInfo(new PasswordOnly(password));
                session.setServerAliveInterval(30_000);
                session.connect(TIMEOUT_MS);
                SESSIONS.put(sessionKey(), session);
                return session;
            } catch (JSchException e) {
                throw explain(e);
            }
        }
    }

    /** The computer's own SSH keys, tried before the password; ones that need another passphrase are skipped. */
    private void addOwnKeys(JSch jsch) {
        Path ssh = Path.of(System.getProperty("user.home"), ".ssh");
        for (String name : List.of("id_ed25519", "id_ecdsa", "id_rsa")) {
            Path key = ssh.resolve(name);
            if (!Files.isRegularFile(key)) {
                continue;
            }
            try {
                jsch.addIdentity(key.toString());
            } catch (JSchException unencryptedFailed) {
                try {
                    if (!password.isEmpty()) {
                        jsch.addIdentity(key.toString(), password); // The password may be the key's passphrase.
                    }
                } catch (JSchException ignored) {
                    // Encrypted with another passphrase.
                }
            }
        }
    }

    private IOException explain(JSchException e) {
        Throwable cause = e.getCause();
        String where = host + (port == 22 ? "" : ":" + port);
        if (e instanceof JSchChangedHostKeyException) {
            return new IOException("The SFTP server at " + where + " isn't the one SaveLogic connected to before (its "
                    + "identity changed), so SaveLogic won't send your saves to it. If you replaced or reset the server, "
                    + "delete .savelogic/sftp_known_hosts in your Minecraft folder and try again.", e);
        }
        if (cause instanceof UnknownHostException) {
            return new IOException("Can't find the server " + host + ". Check the address, and that this computer is on "
                    + "the same network as it.", e);
        }
        if (cause instanceof ConnectException) {
            return new IOException("Can't connect to " + where + ". Check that the server is on and SFTP (SSH) is turned "
                    + "on for it.", e);
        }
        String message = String.valueOf(e.getMessage());
        if (message.contains("Auth fail") || message.contains("Auth cancel")) {
            return new IOException("The SFTP server didn't accept the user name \"" + user + "\" with that password.", e);
        }
        if (message.contains("timeout") || message.contains("timed out")) {
            return new IOException("The SFTP server at " + where + " didn't answer in time.", e);
        }
        return new IOException("Couldn't connect to the SFTP server: " + message, e);
    }

    private ChannelSftp channel() throws IOException {
        try {
            ChannelSftp channel = (ChannelSftp) session().openChannel("sftp");
            channel.connect(TIMEOUT_MS);
            return channel;
        } catch (JSchException e) {
            // The shared connection may have dropped; reconnect once.
            synchronized (SESSIONS) {
                Session stale = SESSIONS.remove(sessionKey());
                if (stale != null) {
                    stale.disconnect();
                }
            }
            try {
                ChannelSftp channel = (ChannelSftp) session().openChannel("sftp");
                channel.connect(TIMEOUT_MS);
                return channel;
            } catch (JSchException again) {
                throw explain(again);
            }
        }
    }

    private interface SftpAction<T> {
        T run(ChannelSftp channel) throws SftpException, IOException;
    }

    /** Runs a quick step on the shared channel. */
    private <T> T with(SftpAction<T> action) throws IOException {
        Object lock;
        synchronized (LOCKS) {
            lock = LOCKS.computeIfAbsent(sessionKey(), k -> new Object());
        }
        synchronized (lock) {
            ChannelSftp channel = SHARED.get(sessionKey());
            if (channel == null || !channel.isConnected()) {
                channel = channel();
                SHARED.put(sessionKey(), channel);
            }
            try {
                return action.run(channel);
            } catch (SftpException e) {
                if (!channel.isConnected()) {
                    SHARED.remove(sessionKey()); // Opened afresh next time.
                }
                throw new IOException("SFTP: " + e.getMessage(), e);
            }
        }
    }

    /** Runs a long step (an upload) on a channel of its own, so quick steps don't wait for it. */
    private <T> T withOwn(SftpAction<T> action) throws IOException {
        ChannelSftp channel = channel();
        try {
            return action.run(channel);
        } catch (SftpException e) {
            throw new IOException("SFTP: " + e.getMessage(), e);
        } finally {
            channel.disconnect();
        }
    }

    private String full(String path) {
        if (path.isEmpty()) {
            return root.isEmpty() ? "." : root;
        }
        return root.isEmpty() ? path : root + "/" + path;
    }

    private static boolean missing(SftpException e) {
        return e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE;
    }

    private static SftpATTRS statOrNull(ChannelSftp channel, String path) throws SftpException {
        try {
            return channel.stat(path);
        } catch (SftpException e) {
            if (missing(e)) {
                return null;
            }
            throw e;
        }
    }

    // --- FileTreeStore ---

    @Override
    protected void checkRoot() throws IOException {
        with(channel -> {
            SftpATTRS attrs = statOrNull(channel, full(""));
            if (attrs == null) {
                try {
                    channel.mkdir(full(""));
                } catch (SftpException e) {
                    throw new IOException("The folder " + full("") + " doesn't exist on the SFTP server, and SaveLogic "
                            + "couldn't create it: " + e.getMessage(), e);
                }
            } else if (!attrs.isDir()) {
                throw new IOException(full("") + " on the SFTP server is a file, not a folder.");
            }
            return null;
        });
    }

    @Override
    protected List<Entry> list(String dir) throws IOException {
        return with(channel -> {
            List<Entry> entries = new ArrayList<>();
            Vector<ChannelSftp.LsEntry> listing;
            try {
                listing = channel.ls(full(dir));
            } catch (SftpException e) {
                if (missing(e)) {
                    return entries;
                }
                throw e;
            }
            for (ChannelSftp.LsEntry entry : listing) {
                String name = entry.getFilename();
                if (name.equals(".") || name.equals("..")) {
                    continue;
                }
                SftpATTRS attrs = entry.getAttrs();
                entries.add(new Entry(name, attrs.isDir(), attrs.getSize(), Instant.ofEpochSecond(attrs.getMTime() & 0xFFFFFFFFL)));
            }
            return entries;
        });
    }

    @Override
    protected boolean exists(String path) throws IOException {
        return with(channel -> statOrNull(channel, full(path)) != null);
    }

    @Override
    protected void makeDir(String dir) throws IOException {
        with(channel -> {
            if (statOrNull(channel, full(dir)) == null) {
                channel.mkdir(full(dir));
            }
            return null;
        });
    }

    @Override
    protected InputStream read(String path) throws IOException {
        ChannelSftp channel = channel();
        try {
            InputStream in = channel.get(full(path));
            return new FilterInputStream(in) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        channel.disconnect();
                    }
                }
            };
        } catch (SftpException e) {
            channel.disconnect();
            throw new IOException("SFTP: " + e.getMessage() + " (" + path + ")", e);
        }
    }

    @Override
    protected void write(String path, Path source, Progress progress) throws IOException {
        try (InputStream in = Files.newInputStream(source)) {
            upload(path, in, progress);
        }
    }

    @Override
    protected void writeBytes(String path, byte[] data) throws IOException {
        upload(path, new ByteArrayInputStream(data), Progress.NONE);
    }

    /** Uploads under a temporary name, then renames over the target, so no one sees a half-written file. */
    private void upload(String path, InputStream in, Progress progress) throws IOException {
        String target = full(path);
        String temp = target + TEMP_SUFFIX;
        withOwn(channel -> {
            try {
                channel.put(in, temp, new SftpProgressMonitor() {
                    private long done;

                    @Override
                    public void init(int op, String src, String dest, long max) {
                    }

                    @Override
                    public boolean count(long count) {
                        done += count;
                        progress.bytes(done);
                        return true;
                    }

                    @Override
                    public void end() {
                    }
                }, ChannelSftp.OVERWRITE);
                // SFTP's rename won't replace an existing file on most servers.
                if (statOrNull(channel, target) != null) {
                    channel.rm(target);
                }
                channel.rename(temp, target);
            } catch (SftpException e) {
                try {
                    channel.rm(temp);
                } catch (SftpException ignored) {
                }
                throw e;
            }
            return null;
        });
    }

    @Override
    protected void delete(String path) throws IOException {
        with(channel -> {
            SftpATTRS attrs = statOrNull(channel, full(path));
            if (attrs != null) {
                if (attrs.isDir()) {
                    channel.rmdir(full(path));
                } else {
                    channel.rm(full(path));
                }
            }
            return null;
        });
    }

    // --- Server identities ---

    /**
     * Server identities SaveLogic has seen, one "host key" line each. An unknown server is remembered and trusted
     * (as ssh does when you answer yes the first time); a known server with a different key is refused.
     */
    static final class RememberedHostKeys implements HostKeyRepository {
        private final Path file;

        RememberedHostKeys(Path file) {
            this.file = file;
        }

        private synchronized List<String[]> load() {
            List<String[]> entries = new ArrayList<>();
            try {
                if (Files.exists(file)) {
                    for (String line : Files.readAllLines(file)) {
                        String[] parts = line.trim().split("\\s+");
                        if (parts.length == 2) {
                            entries.add(parts);
                        }
                    }
                }
            } catch (IOException e) {
                // Treated as knowing no servers.
            }
            return entries;
        }

        @Override
        public synchronized int check(String host, byte[] key) {
            String encoded = Base64.getEncoder().encodeToString(key);
            boolean known = false;
            for (String[] entry : load()) {
                if (entry[0].equals(host)) {
                    if (entry[1].equals(encoded)) {
                        return OK;
                    }
                    known = true;
                }
            }
            if (known) {
                return CHANGED;
            }
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, host + " " + encoded + "\n", StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (IOException e) {
                // Trusted for this connection only.
            }
            return OK;
        }

        @Override
        public void add(HostKey hostkey, UserInfo ui) {
            // check() already remembers new servers.
        }

        @Override
        public void remove(String host, String type) {
        }

        @Override
        public void remove(String host, String type, byte[] key) {
        }

        @Override
        public String getKnownHostsRepositoryID() {
            return "SaveLogic";
        }

        @Override
        public HostKey[] getHostKey() {
            return keys(null);
        }

        @Override
        public HostKey[] getHostKey(String host, String type) {
            return keys(host);
        }

        private HostKey[] keys(String host) {
            List<HostKey> keys = new ArrayList<>();
            for (String[] entry : load()) {
                if (host == null || entry[0].equals(host)) {
                    try {
                        keys.add(new HostKey(entry[0], Base64.getDecoder().decode(entry[1])));
                    } catch (JSchException | IllegalArgumentException ignored) {
                    }
                }
            }
            return keys.toArray(new HostKey[0]);
        }
    }

    /** Answers a server that asks for the password interactively; never prompts the player. */
    private record PasswordOnly(String password) implements UserInfo, UIKeyboardInteractive {
        @Override
        public String[] promptKeyboardInteractive(String destination, String name, String instruction, String[] prompt,
                                                  boolean[] echo) {
            if (password.isEmpty()) {
                return null;
            }
            String[] answers = new String[prompt.length];
            java.util.Arrays.fill(answers, password); // Servers that ask for the password this way ask one question.
            return answers;
        }

        @Override public String getPassphrase() { return null; }
        @Override public String getPassword() { return password; }
        @Override public boolean promptPassword(String message) { return !password.isEmpty(); }
        @Override public boolean promptPassphrase(String message) { return false; }
        @Override public boolean promptYesNo(String message) { return false; }
        @Override public void showMessage(String message) { }
    }
}
