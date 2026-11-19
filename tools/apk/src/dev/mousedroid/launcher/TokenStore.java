package dev.mousedroid.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The Steam account name and refresh token, AES-GCM encrypted with a key that lives in the
 * Android Keystore (as SilksongAndroid's TokenStore). The password is never stored.
 */
public final class TokenStore
{
    public static final class Credentials
    {
        public final String accountName, refreshToken;
        public Credentials(String accountName, String refreshToken)
        {
            this.accountName = accountName;
            this.refreshToken = refreshToken;
        }
    }

    private static final String PREFS = "mousedroid_steam_v1";
    private static final String ALIAS = "mousedroid_steam_v1";
    private static final String TRANSFORM = "AES/GCM/NoPadding";
    private final SharedPreferences prefs;

    public TokenStore(Context context)
    {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public Credentials read()
    {
        String account = readString("account"), token = readString("token");
        return account == null || token == null ? null : new Credentials(account, token);
    }

    public void write(Credentials c)
    {
        writeString("account", c.accountName);
        writeString("token", c.refreshToken);
    }

    public void clear()
    {
        prefs.edit().clear().apply();
        try
        {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(ALIAS);
        }
        catch (Exception ignored) {}
    }

    private String readString(String name)
    {
        String enc = prefs.getString(name, null);
        if (enc == null) return null;
        try
        {
            byte[] blob = Base64.decode(enc, Base64.NO_WRAP);
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Arrays.copyOfRange(blob, 0, 12)));
            return new String(c.doFinal(blob, 12, blob.length - 12), StandardCharsets.UTF_8);
        }
        catch (Exception e)
        {
            return null; // key gone (reset) or tampered: treat as signed out
        }
    }

    private void writeString(String name, String value)
    {
        try
        {
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV(), ct = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] blob = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, blob, 0, iv.length);
            System.arraycopy(ct, 0, blob, iv.length, ct.length);
            prefs.edit().putString(name, Base64.encodeToString(blob, Base64.NO_WRAP)).apply();
        }
        catch (Exception e)
        {
            throw new RuntimeException("Could not store the Steam sign-in", e);
        }
    }

    private static SecretKey key() throws Exception
    {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        KeyStore.Entry e = ks.getEntry(ALIAS, null);
        if (e instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) e).getSecretKey();
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return gen.generateKey();
    }
}
