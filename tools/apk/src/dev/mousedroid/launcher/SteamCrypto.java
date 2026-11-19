package dev.mousedroid.launcher;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.security.Provider;
import java.security.Security;

/**
 * Makes "BC" mean the real BouncyCastle (from SilksongAndroid's SteamCrypto).
 *
 * Android ships a cut-down provider named BC, and Security.insertProviderAt does nothing when
 * a provider of that name exists. JavaSteam registers BouncyCastle that way and then asks "BC"
 * for algorithms Android's does not have. Removing Android's first lets the real one in.
 * Appended, not inserted first: first place would make it the default for TLS too, which then
 * runs pure-Java AES.
 */
final class SteamCrypto
{
    private static boolean installed;

    private SteamCrypto() {}

    static synchronized void install()
    {
        if (installed) return;
        installed = true;
        try
        {
            Provider existing = Security.getProvider("BC");
            if (existing != null && existing.getClass() != BouncyCastleProvider.class) Security.removeProvider("BC");
            Security.addProvider(new BouncyCastleProvider());
        }
        catch (Throwable t)
        {
            LauncherLog.log("Could not install BouncyCastle", t);
        }
    }
}
