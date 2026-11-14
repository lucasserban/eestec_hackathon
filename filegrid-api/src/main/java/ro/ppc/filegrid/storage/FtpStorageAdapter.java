package ro.ppc.filegrid.storage;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPReply;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.CountingInputStream;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.config.FileGridProperties;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * FTP adapter (Apache Commons Net). Streams in both directions, binary mode,
 * passive mode. Uploads go to "{key}.part-{uuid}" and are renamed on success, so
 * readers never observe a partial file. Concurrency is capped to stay within
 * the server's passive port range.
 */
@Component
public class FtpStorageAdapter implements StorageEngine {

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int connectTimeoutMs;
    private final Duration dataTimeout;
    private final Semaphore permits;
    private final Set<String> knownDirs = ConcurrentHashMap.newKeySet();

    public FtpStorageAdapter(FileGridProperties props) {
        FileGridProperties.Ftp cfg = props.storage().ftp();
        this.host = cfg.host();
        this.port = cfg.port();
        this.username = cfg.username();
        this.password = cfg.password();
        this.connectTimeoutMs = (int) cfg.connectTimeout().toMillis();
        this.dataTimeout = cfg.dataTimeout();
        this.permits = new Semaphore(Math.max(1, cfg.maxConcurrent()), true);
    }

    @Override
    public StorageType type() { return StorageType.FTP; }

    private void acquire() {
        try {
            if (!permits.tryAcquire(10, TimeUnit.SECONDS)) {
                throw new StorageException(type(), "all FTP connections busy");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException(type(), "interrupted waiting for FTP connection");
        }
    }

    private FTPClient connect() throws IOException {
        FTPClient c = new FTPClient();
        c.setConnectTimeout(connectTimeoutMs);
        c.setDefaultTimeout(connectTimeoutMs);
        c.setDataTimeout(dataTimeout);
        c.setBufferSize(256 * 1024);
        // Inside Docker the PASV reply may carry an address the client cannot
        // route to; always connect data channels to the control-channel peer.
        c.setPassiveNatWorkaroundStrategy(hostname -> c.getRemoteAddress().getHostAddress());
        c.connect(host, port);
        if (!FTPReply.isPositiveCompletion(c.getReplyCode())) {
            disconnect(c);
            throw new IOException("FTP server refused connection: " + c.getReplyString());
        }
        c.setSoTimeout((int) dataTimeout.toMillis());
        if (!c.login(username, password)) {
            disconnect(c);
            throw new IOException("FTP login failed: " + c.getReplyString());
        }
        c.enterLocalPassiveMode();
        c.setFileType(FTP.BINARY_FILE_TYPE);
        return c;
    }

    private static void disconnect(FTPClient c) {
        if (c == null) return;
        try {
            if (c.isConnected()) {
                try { c.logout(); } catch (IOException ignored) { }
                c.disconnect();
            }
        } catch (IOException ignored) {
            // best effort
        }
    }

    private void ensureParentDirs(FTPClient c, String key) throws IOException {
        int slash = key.lastIndexOf('/');
        if (slash <= 0) return;
        String dir = key.substring(0, slash);
        if (knownDirs.contains(dir)) return;
        StringBuilder path = new StringBuilder();
        for (String part : dir.split("/")) {
            if (part.isEmpty()) continue;
            if (!path.isEmpty()) path.append('/');
            path.append(part);
            String p = path.toString();
            if (!knownDirs.contains(p)) {
                c.makeDirectory(p); // fails harmlessly if it already exists
                knownDirs.add(p);
            }
        }
    }

    @Override
    public long storeStream(String key, InputStream in, long contentLength) {
        acquire();
        FTPClient c = null;
        String tmp = key + ".part-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            c = connect();
            ensureParentDirs(c, key);
            CountingInputStream counting = new CountingInputStream(in);
            if (!c.storeFile(tmp, counting)) {
                knownDirs.clear(); // directory cache may be stale (e.g. server wiped)
                throw new IOException("STOR failed: " + c.getReplyString().trim());
            }
            if (contentLength >= 0 && counting.count() != contentLength) {
                c.deleteFile(tmp);
                throw new IOException("source ended after " + counting.count() + " of " + contentLength + " bytes");
            }
            c.deleteFile(key); // RNTO onto an existing file is not portable
            if (!c.rename(tmp, key)) {
                throw new IOException("RNFR/RNTO failed: " + c.getReplyString().trim());
            }
            return counting.count();
        } catch (Exception e) {
            if (c != null && c.isConnected()) {
                try { c.deleteFile(tmp); } catch (IOException ignored) { }
            }
            throw TamperSupport.wrap(type(), "STOR " + key, e);
        } finally {
            disconnect(c);
            permits.release();
        }
    }

    @Override
    public InputStream retrieveStream(String key) {
        acquire();
        FTPClient c = null;
        try {
            c = connect();
            InputStream data = c.retrieveFileStream(key);
            if (data == null) {
                int code = c.getReplyCode();
                String reply = c.getReplyString();
                disconnect(c);
                permits.release();
                if (code == 550) throw new StorageNotFoundException(type(), key);
                throw new StorageException(type(), "RETR " + key + " failed: " + reply);
            }
            final FTPClient client = c;
            return new FilterInputStream(data) {
                private boolean closed;

                @Override
                public void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    try {
                        super.close();
                        client.completePendingCommand();
                    } catch (IOException ignored) {
                        // transfer aborted early — the connection is discarded anyway
                    } finally {
                        disconnect(client);
                        permits.release();
                    }
                }
            };
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            disconnect(c);
            permits.release();
            throw TamperSupport.wrap(type(), "RETR " + key, e);
        }
    }

    @Override
    public void delete(String key) {
        acquire();
        FTPClient c = null;
        try {
            c = connect();
            if (!c.deleteFile(key) && c.getReplyCode() != 550) {
                throw new IOException("DELE failed: " + c.getReplyString().trim());
            }
        } catch (Exception e) {
            throw TamperSupport.wrap(type(), "DELE " + key, e);
        } finally {
            disconnect(c);
            permits.release();
        }
    }

    @Override
    public HealthStatus healthCheck() {
        long t0 = System.nanoTime();
        FTPClient c = null;
        try {
            c = connect();
            if (!c.sendNoOp()) throw new IOException("NOOP failed: " + c.getReplyString());
            return new HealthStatus(true, (System.nanoTime() - t0) / 1e6, "login + NOOP ok");
        } catch (Exception e) {
            return new HealthStatus(false, (System.nanoTime() - t0) / 1e6, e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            disconnect(c);
        }
    }

    @Override
    public TamperResult tamper(String key, long offset) {
        return TamperSupport.viaTempFile(this, key, offset);
    }
}
