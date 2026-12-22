package com.meshmessenger.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

// Encrypted storage for the locked-group book. The whole book
// (group keys and member secrets included) is AES-GCM encrypted
// with a key that lives in the Android KeyStore and never leaves
// the phone. Secrets are never logged or shown. This storage is
// separate from home-connection settings and from the
// node-network server session.
public final class LockedStore {
    private static final String PREFS = "meshmessenger_locked";
    private static final String KEY_ALIAS = "mesh_messenger_locked_book";
    private static LockedStore instance;

    private final SharedPreferences prefs;
    private LockedBook book;

    public static synchronized LockedStore get(Context context) {
        if (instance == null) {
            instance = new LockedStore(context.getApplicationContext());
        }
        return instance;
    }

    private LockedStore(Context context) {
        this.prefs = context.getSharedPreferences(PREFS, 0);
        this.book = load();
    }

    public synchronized LockedBook book() {
        return this.book;
    }

    public synchronized boolean save() {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(
                    this.book.serialize().getBytes(StandardCharsets.UTF_8));
            return this.prefs.edit()
                    .putString("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                    .putString("book", Base64.encodeToString(ct, Base64.NO_WRAP))
                    .commit();
        } catch (Exception e) {
            return false;
        }
    }

    private LockedBook load() {
        try {
            String iv64 = this.prefs.getString("iv", "");
            String ct64 = this.prefs.getString("book", "");
            if (iv64.isEmpty() || ct64.isEmpty()) {
                return new LockedBook();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(),
                    new GCMParameterSpec(128,
                            Base64.decode(iv64, Base64.NO_WRAP)));
            byte[] plain = cipher.doFinal(Base64.decode(ct64, Base64.NO_WRAP));
            return LockedBook.deserialize(
                    new String(plain, StandardCharsets.UTF_8));
        } catch (Exception e) {
            // Unreadable book (key gone / damaged): start empty.
            // Groups can be re-provisioned with a fresh bundle.
            return new LockedBook();
        }
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return (SecretKey) ks.getKey(KEY_ALIAS, null);
        }
        KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    // One MLG1 envelope heard on the mesh. Returns true when the
    // locked book changed (filed / key updated / notice), so the
    // caller can refresh the screen and notify.
    public synchronized boolean onEnvelope(String text) {
        if (text != null && text.startsWith("MLGRC1:")) {
            Logic.Receipt receipt = Logic.verifyReceipt(
                    text, this.book.serverPublicKey);
            // Verified receipt marks only the exact message its
            // ref names (tagHex:memberId:messageId); a receipt
            // for anything else changes nothing.
            if (receipt != null
                    && this.book.applyVerifiedReceipt(receipt)) {
                save();
                return true;
            }
            return false;
        }
        if (text != null && text.startsWith(PublicAccess.PREFIX)) {
            boolean changed = PublicAccess.onFrame(this.book, text);
            if (changed) {
                save();
            }
            return changed;
        }
        LockedBook.Incoming result = this.book.onEnvelope(
                text, System.currentTimeMillis() / 1000L);
        if (result == LockedBook.Incoming.FILED
                || result == LockedBook.Incoming.OWN_RELAY
                || result == LockedBook.Incoming.KEY_UPDATED
                || result == LockedBook.Incoming.NOTICE) {
            save();
            return true;
        }
        return false;
    }
}
