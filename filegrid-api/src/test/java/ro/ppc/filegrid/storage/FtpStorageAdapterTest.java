package ro.ppc.filegrid.storage;

import org.apache.ftpserver.DataConnectionConfigurationFactory;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.ftplet.Authority;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.usermanager.PropertiesUserManagerFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ro.ppc.filegrid.benchmark.SyntheticInputStream;
import ro.ppc.filegrid.config.FileGridProperties;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs the FTP adapter against a real (embedded Apache MINA) FTP server. */
class FtpStorageAdapterTest {

    @TempDir
    static Path home;
    static FtpServer server;
    static FtpStorageAdapter adapter;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        FtpServerFactory sf = new FtpServerFactory();
        ListenerFactory lf = new ListenerFactory();
        lf.setPort(port);
        DataConnectionConfigurationFactory dc = new DataConnectionConfigurationFactory();
        dc.setPassivePorts("42000-42100");
        lf.setDataConnectionConfiguration(dc.createDataConnectionConfiguration());
        sf.addListener("default", lf.createListener());
        sf.setUserManager(new PropertiesUserManagerFactory().createUserManager());
        BaseUser user = new BaseUser();
        user.setName("filegrid");
        user.setPassword("secret");
        user.setHomeDirectory(home.toString());
        user.setAuthorities(List.<Authority>of(new WritePermission()));
        sf.getUserManager().save(user);
        server = sf.createServer();
        server.start();

        FileGridProperties props = new FileGridProperties("test", null, null,
                new FileGridProperties.Storage(null,
                        new FileGridProperties.Ftp("127.0.0.1", port, "filegrid", "secret",
                                Duration.ofSeconds(3), Duration.ofSeconds(10), 8),
                        null, Duration.ofSeconds(5), 3, Duration.ofSeconds(10)),
                null, null, null, null, null, null, null);
        adapter = new FtpStorageAdapter(props);
    }

    @AfterAll
    static void stop() {
        if (server != null) server.stop();
    }

    @Test
    void storeRetrieveDeleteWithNestedDirectories() throws IOException {
        long size = 3 * 1024 * 1024 + 7;
        String key = "drone_videos/2026/11/14/abc";
        assertThat(adapter.storeStream(key, new SyntheticInputStream(size, 9), size)).isEqualTo(size);
        assertThat(Files.size(home.resolve(key))).isEqualTo(size);
        // no temp ".part" leftovers: the upload was renamed atomically
        try (var files = Files.list(home.resolve("drone_videos/2026/11/14"))) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).containsExactly("abc");
        }
        try (InputStream in = adapter.retrieveStream(key)) {
            assertThat(in.readAllBytes()).isEqualTo(new SyntheticInputStream(size, 9).readAllBytes());
        }
        adapter.delete(key);
        assertThat(Files.exists(home.resolve(key))).isFalse();
    }

    @Test
    void overwriteReplacesContent() throws IOException {
        String key = "fault_records/x";
        adapter.storeStream(key, new ByteArrayInputStream("old".getBytes()), 3);
        adapter.storeStream(key, new ByteArrayInputStream("new-content".getBytes()), 11);
        assertThat(Files.readString(home.resolve(key))).isEqualTo("new-content");
    }

    @Test
    void missingFileIsNotFound() {
        assertThatThrownBy(() -> adapter.retrieveStream("does/not/exist")).isInstanceOf(StorageNotFoundException.class);
    }

    @Test
    void healthCheckAndTamper() throws IOException {
        assertThat(adapter.healthCheck().up()).isTrue();
        String key = "connection_docs/t";
        byte[] data = new SyntheticInputStream(5000, 3).readAllBytes();
        adapter.storeStream(key, new ByteArrayInputStream(data), data.length);
        StorageEngine.TamperResult r = adapter.tamper(key, -1);
        byte[] after = Files.readAllBytes(home.resolve(key));
        assertThat(r.offset()).isEqualTo(2500);
        assertThat(after[2500]).isEqualTo((byte) (data[2500] ^ 0xFF));
    }
}
