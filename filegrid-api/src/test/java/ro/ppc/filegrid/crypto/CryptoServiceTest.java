package ro.ppc.filegrid.crypto;

import org.junit.jupiter.api.Test;
import ro.ppc.filegrid.config.FileGridProperties;

import java.io.ByteArrayInputStream;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CryptoServiceTest {

    static CryptoService service(byte[] master) {
        FileGridProperties props = new FileGridProperties("test", null,
                new FileGridProperties.Crypto(Base64.getEncoder().encodeToString(master), 65536),
                null, null, null, null, null, null, null, null);
        return new CryptoService(props);
    }

    static byte[] randomKey() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        return k;
    }

    @Test
    void envelopeRoundTrip() throws Exception {
        CryptoService crypto = service(randomKey());
        UUID id = UUID.randomUUID();
        CryptoService.Material m = crypto.newMaterial(id);
        byte[] plain = "personal data".repeat(10_000).getBytes();
        byte[] ct = crypto.encrypt(new ByteArrayInputStream(plain), m, id).readAllBytes();
        assertThat((long) ct.length).isEqualTo(crypto.ciphertextSize(plain.length));
        byte[] back = crypto.decrypt(new ByteArrayInputStream(ct), m.wrappedDek(), m.keyId(), id).readAllBytes();
        assertThat(back).isEqualTo(plain);
    }

    @Test
    void wrappedKeyIsBoundToFileAndMasterKey() {
        byte[] master = randomKey();
        CryptoService crypto = service(master);
        UUID id = UUID.randomUUID();
        CryptoService.Material m = crypto.newMaterial(id);
        assertThatThrownBy(() -> crypto.unwrap(m.wrappedDek(), UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service(randomKey()).unwrap(m.wrappedDek(), id)).isInstanceOf(IllegalStateException.class);
        assertThat(crypto.unwrap(m.wrappedDek(), id)).isEqualTo(m.dek());
    }

    @Test
    void rejectsShortMasterKey() {
        assertThatThrownBy(() -> service(new byte[16])).isInstanceOf(IllegalStateException.class);
    }
}
