package ro.ppc.filegrid.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.storage.CircuitBreaker;
import ro.ppc.filegrid.upload.ChunkAssemblyAccess;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PolicyAndPipelineTest {

    @Test
    void connectionDocsCannotDisableEncryption() {
        assertThatThrownBy(() -> PolicyService.validate(FileCategory.CONNECTION_DOCS, StorageType.S3, StorageType.DB, false, 1))
                .isInstanceOf(ApiException.class).hasMessageContaining("personal data");
        assertThatCode(() -> PolicyService.validate(FileCategory.CONNECTION_DOCS, StorageType.S3, StorageType.DB, true, 1))
                .doesNotThrowAnyException();
    }

    @Test
    void primaryAndFallbackMustDiffer() {
        assertThatThrownBy(() -> PolicyService.validate(FileCategory.FAULT_RECORDS, StorageType.FTP, StorageType.FTP, false, 1))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void retriesAreBounded() {
        assertThatThrownBy(() -> PolicyService.validate(FileCategory.DRONE_VIDEOS, StorageType.FTP, StorageType.S3, false, 9))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void circuitOpensAfterThresholdAndRecovers() throws InterruptedException {
        CircuitBreaker cb = new CircuitBreaker(3, Duration.ofMillis(100));
        cb.onFailure();
        cb.onFailure();
        assertThat(cb.allowRequest()).isTrue();
        cb.onFailure();
        assertThat(cb.allowRequest()).isFalse();
        Thread.sleep(120);
        assertThat(cb.allowRequest()).isTrue(); // half-open probe
        cb.onFailure();
        assertThat(cb.allowRequest()).isFalse();
        Thread.sleep(120);
        assertThat(cb.allowRequest()).isTrue();
        cb.onSuccess();
        assertThat(cb.state()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void chunksAreReassembledInOrderLazily(@TempDir Path dir) throws IOException {
        for (int i = 0; i < 12; i++) {
            Files.writeString(dir.resolve(i + ".part"), "<" + i + ">");
        }
        try (InputStream in = ChunkAssemblyAccess.open(dir, 12, 0)) {
            StringBuilder expected = new StringBuilder();
            for (int i = 0; i < 12; i++) expected.append('<').append(i).append('>');
            assertThat(new String(in.readAllBytes())).isEqualTo(expected.toString());
        }
    }
}
