package ro.ppc.filegrid.crypto;

import org.springframework.stereotype.Service;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.config.FileGridProperties;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/**
 * Envelope encryption: every file gets a fresh random 256-bit data key (DEK).
 * The DEK encrypts the file stream (segmented AES-256-GCM) inside FileGrid,
 * before any byte reaches a storage backend. The DEK itself is wrapped with the
 * master key (KEK, from the environment) and stored only in FileGrid's metadata
 * DB — a breached storage backend holds nothing but ciphertext.
 */
@Service
public class CryptoService {

    public record Material(byte[] dek, String wrappedDek, String keyId) {}

    private final SecretKeySpec kek;
    private final String keyId;
    private final int segmentSize;
    private final SecureRandom random = new SecureRandom();

    public CryptoService(FileGridProperties props) {
        String b64 = props.crypto().masterKey();
        if (b64 == null || b64.isBlank()) {
            throw new IllegalStateException("filegrid.crypto.master-key (MASTER_KEY) is not set — run ./start.sh to generate .env");
        }
        byte[] key = Base64.getDecoder().decode(b64.trim());
        if (key.length != 32) {
            throw new IllegalStateException("MASTER_KEY must be 32 random bytes, base64-encoded (got " + key.length + " bytes)");
        }
        this.kek = new SecretKeySpec(key, "AES");
        this.keyId = "kek-" + Hashing.sha256Hex(key).substring(0, 12);
        this.segmentSize = props.crypto().segmentSize() > 0 ? props.crypto().segmentSize() : 65536;
    }

    public int segmentSize() { return segmentSize; }
    public String keyId() { return keyId; }

    public long ciphertextSize(long plainSize) {
        return StreamingAead.ciphertextSize(plainSize, segmentSize);
    }

    /** Fresh DEK for one storage attempt, already wrapped under the KEK. */
    public Material newMaterial(UUID fileId) {
        byte[] dek = new byte[32];
        random.nextBytes(dek);
        return new Material(dek, wrap(dek, fileId), keyId);
    }

    public StreamingAead.EncryptingInputStream encrypt(InputStream plain, Material m, UUID fileId) {
        return new StreamingAead.EncryptingInputStream(plain, m.dek(), fileId.toString(), segmentSize, random);
    }

    public StreamingAead.DecryptingInputStream decrypt(InputStream ciphertext, String wrappedDek, String storedKeyId, UUID fileId) {
        if (storedKeyId != null && !storedKeyId.equals(keyId)) {
            throw new IllegalStateException("File was encrypted under key " + storedKeyId + " but the active master key is " + keyId);
        }
        return new StreamingAead.DecryptingInputStream(ciphertext, unwrap(wrappedDek, fileId), fileId.toString());
    }

    String wrap(byte[] dek, UUID fileId) {
        try {
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, kek, new GCMParameterSpec(128, nonce));
            c.updateAAD(("filegrid-dek-v1|" + fileId).getBytes(StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(dek);
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(12 + ct.length).put(nonce).put(ct).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("DEK wrap failed", e);
        }
    }

    byte[] unwrap(String wrapped, UUID fileId) {
        try {
            byte[] all = Base64.getDecoder().decode(wrapped);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, kek, new GCMParameterSpec(128, all, 0, 12));
            c.updateAAD(("filegrid-dek-v1|" + fileId).getBytes(StandardCharsets.UTF_8));
            return c.doFinal(all, 12, all.length - 12);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("DEK unwrap failed (wrong master key or tampered metadata)", e);
        }
    }
}
