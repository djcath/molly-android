/**
 * Copyright (C) 2011 Whisper Systems
 * Copyright (C) 2013 Open Whisper Systems
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.thoughtcrime.securesms.crypto;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.os.Build;

import org.signal.core.util.crypto.KeyStoreHelper;
import org.signal.core.util.logging.Log;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.protocol.ecc.ECKeyPair;
import org.signal.libsignal.protocol.ecc.ECPrivateKey;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.core.util.Base64;
import org.signal.core.util.Util;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.UnrecoverableEntryException;
import java.util.Arrays;
import java.util.UUID;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Helper class for generating and securely storing a MasterSecret.
 *
 * @author Moxie Marlinspike
 */

public class MasterSecretUtil {

  private static final String TAG = Log.tag(MasterSecretUtil.class);

  private static final char[] UNENCRYPTED_PASSPHRASE = "unencrypted".toCharArray();

  private static final String PREFERENCES_NAME = "MasterKeys";

  private static final String KEY_ALIAS_DEFAULT = "MollySecret";

  private static final String ASYMMETRIC_LOCAL_PUBLIC_DJB   = "asymmetric_master_secret_curve25519_public";
  private static final String ASYMMETRIC_LOCAL_PRIVATE_DJB  = "asymmetric_master_secret_curve25519_private";

  public static void changeMasterSecretPassphrase(Context context,
                                                   MasterSecret masterSecret,
                                                   char[] newPassphrase)
  {
    SharedPreferences.Editor prefs = getSharedPreferences(context).edit();

    String keyStoreAlias = null;
    String savedKeyStoreAlias = retrieve(context, "keystore_alias", KEY_ALIAS_DEFAULT);

    SecureSecretKeySpec secretKey;

    if (isUnencryptedPassphrase(newPassphrase)) {
      secretKey = getUnencryptedKey();
    } else {
      PassphraseBasedKdf kdf = new PassphraseBasedKdf();

      System.gc();

      kdf.findParameters(Util.getSystemAvailableMemory(context) / 2);

      keyStoreAlias = UUID.randomUUID().toString();
      kdf.setHmacKey(KeyStoreHelper.createKeyStoreEntryHmac(keyStoreAlias, hasStrongBox(context)));

      byte[] passphraseSalt = generateSalt();

      prefs.putString("passphrase_salt", Base64.encodeWithPadding(passphraseSalt));
      prefs.putString("kdf_parameters", kdf.getParameters());
      prefs.putLong("kdf_elapsed", kdf.getElapsedTimeMillis());

      secretKey = kdf.deriveKey(newPassphrase, passphraseSalt);
    }

    byte[] encryptionIV          = generateIV();
    byte[] combinedSecrets       = Util.combine(masterSecret.getEncryptionKey().getEncoded(),
                                                masterSecret.getMacKey().getEncoded());
    byte[] encryptedMasterSecret = encrypt(encryptionIV, combinedSecrets, secretKey);

    Arrays.fill(combinedSecrets, (byte) 0);
    secretKey.destroy();

    prefs.putString("encryption_iv", Base64.encodeWithPadding(encryptionIV));
    prefs.putString("master_secret", Base64.encodeWithPadding(encryptedMasterSecret));
    prefs.putBoolean("passphrase_initialized", true);
    prefs.putBoolean("keystore_initialized", keyStoreAlias != null);
    prefs.putString("keystore_alias", keyStoreAlias);

    // VEILD: A new passphrase means a new salt and keystore key, so any duress passphrase can
    // no longer be checked. Replace the duress slot with random bytes (it is always present,
    // so its existence doesn't reveal whether a duress passphrase is set).
    writeRandomDuressSlot(prefs);

    if (!prefs.commit()) {
      throw new AssertionError("failed to save preferences in MasterSecretUtil");
    }

    if (savedKeyStoreAlias != null) {
      KeyStoreHelper.deleteKeyStoreEntry(savedKeyStoreAlias);
    }
  }

  public static MasterSecret changeMasterSecretPassphrase(Context context,
                                                          char[] originalPassphrase,
                                                          char[] newPassphrase)
      throws InvalidPassphraseException, UnrecoverableKeyException
  {
    MasterSecret masterSecret = getMasterSecret(context, originalPassphrase);
    changeMasterSecretPassphrase(context, masterSecret, newPassphrase);

    return masterSecret;
  }

  public static MasterSecret getMasterSecret(Context context, char[] passphrase)
      throws InvalidPassphraseException, UnrecoverableKeyException
  {
    SecureSecretKeySpec secretKey;

    byte[]  passphraseSalt        = retrieve(context, "passphrase_salt");
    String  serializedParams      = retrieve(context, "kdf_parameters", "");
    byte[]  encryptedMasterSecret = retrieve(context, "master_secret");
    byte[]  encryptionIV          = retrieve(context, "encryption_iv");
    boolean hasKeyStoreSecret     = retrieve(context, "keystore_initialized", false);
    String  keyStoreAlias         = retrieve(context, "keystore_alias", KEY_ALIAS_DEFAULT);

    if (isUnencryptedPassphrase(passphrase)) {
      secretKey = getUnencryptedKey();
    } else {
      PassphraseBasedKdf kdf = new PassphraseBasedKdf();

      kdf.setParameters(serializedParams);

      if (hasKeyStoreSecret) {
        try {
          kdf.setHmacKey(KeyStoreHelper.getKeyStoreEntryHmac(keyStoreAlias));
        } catch (UnrecoverableEntryException e) {
          throw new UnrecoverableKeyException(e);
        }
      }

      secretKey = kdf.deriveKey(passphrase, passphraseSalt);
    }

    try {
      byte[] combinedSecrets  = decrypt(encryptionIV, encryptedMasterSecret, secretKey);
      byte[] encryptionSecret = Util.split(combinedSecrets, 32, 32)[0];
      byte[] macSecret        = Util.split(combinedSecrets, 32, 32)[1];

      Arrays.fill(combinedSecrets, (byte) 0);

      MasterSecret masterSecret = new MasterSecret(encryptionSecret, macSecret);

      Arrays.fill(encryptionSecret, (byte) 0);
      Arrays.fill(macSecret, (byte) 0);

      if (!hasKeyStoreSecret && !isUnencryptedPassphrase(passphrase)) {
        // OS upgraded to API 23 or above
        Log.i(TAG, "KeyStore is available. Forcing master secret re-encryption to use it.");
        changeMasterSecretPassphrase(context, masterSecret, passphrase);
      }

      return masterSecret;
    } catch (BadPaddingException bpe) {
      // VEILD: Same derived key, second slot. Costs one AES-GCM decrypt, so a duress unlock
      // takes the same time as a normal one.
      byte[] decoyKey = tryOpenDuressSlot(context, secretKey);
      if (decoyKey != null) {
        throw new DuressUnlockException(decoyKey);
      }
      throw new InvalidPassphraseException(bpe);
    } finally {
      secretKey.destroy();
    }
  }

  // ---- VEILD: duress passphrase ----

  private static final String DURESS_IV   = "veild_aux_iv";
  private static final String DURESS_SLOT = "veild_aux";
  private static final String DURESS_GEN  = "veild_aux_gen";

  private static final int DECOY_KEY_LENGTH = 32;

  /** Thrown when the duress passphrase matches the real passphrase. */
  public static class SameAsRealPassphraseException extends Exception {}

  private static void writeRandomDuressSlot(SharedPreferences.Editor prefs) {
    prefs.putString(DURESS_IV, Base64.encodeWithPadding(generateIV()));
    prefs.putString(DURESS_SLOT, Base64.encodeWithPadding(Util.getSecretBytes(DECOY_KEY_LENGTH + 16)));
    prefs.putString(DURESS_GEN, Base64.encodeWithPadding(Util.getSecretBytes(16)));
  }

  /** Makes sure the duress slot exists on installs created before this change. */
  public static void ensureDuressSlot(@NonNull Context context) {
    SharedPreferences sp = getSharedPreferences(context);
    if (sp.getBoolean("passphrase_initialized", false) && !sp.contains(DURESS_SLOT)) {
      SharedPreferences.Editor editor = sp.edit();
      writeRandomDuressSlot(editor);
      editor.commit();
    }
  }

  /** Identifies the current duress slot. It changes whenever the slot is rewritten or reset. */
  public static @NonNull String getDuressGeneration(@NonNull Context context) {
    return retrieve(context, DURESS_GEN, "");
  }

  private static @Nullable byte[] tryOpenDuressSlot(Context context, SecretKey secretKey) {
    byte[] iv   = retrieve(context, DURESS_IV);
    byte[] slot = retrieve(context, DURESS_SLOT);
    if (iv == null || slot == null || iv.length != 12 || slot.length != DECOY_KEY_LENGTH + 16) {
      return null;
    }
    try {
      byte[] key = decrypt(iv, slot, secretKey);
      return key.length == DECOY_KEY_LENGTH ? key : null;
    } catch (BadPaddingException e) {
      return null;
    }
  }

  private static SecureSecretKeySpec deriveCurrentKey(Context context, char[] passphrase)
      throws UnrecoverableKeyException
  {
    byte[]  passphraseSalt    = retrieve(context, "passphrase_salt");
    String  serializedParams  = retrieve(context, "kdf_parameters", "");
    boolean hasKeyStoreSecret = retrieve(context, "keystore_initialized", false);
    String  keyStoreAlias     = retrieve(context, "keystore_alias", KEY_ALIAS_DEFAULT);

    PassphraseBasedKdf kdf = new PassphraseBasedKdf();
    kdf.setParameters(serializedParams);

    if (hasKeyStoreSecret) {
      try {
        kdf.setHmacKey(KeyStoreHelper.getKeyStoreEntryHmac(keyStoreAlias));
      } catch (UnrecoverableEntryException e) {
        throw new UnrecoverableKeyException(e);
      }
    }

    return kdf.deriveKey(passphrase, passphraseSalt);
  }

  /**
   * Sets the duress passphrase. Entering it at the lock screen unlocks the decoy (wrapped
   * {@code decoyKey}) instead of the real data. Returns the new duress generation.
   */
  public static @NonNull String setDuressPassphrase(@NonNull Context context,
                                                    @NonNull char[] duressPassphrase,
                                                    @NonNull byte[] decoyKey)
      throws SameAsRealPassphraseException, UnrecoverableKeyException
  {
    if (decoyKey.length != DECOY_KEY_LENGTH) throw new IllegalArgumentException("bad decoy key");
    if (isUnencryptedPassphrase(duressPassphrase)) throw new IllegalArgumentException("reserved passphrase");

    SecureSecretKeySpec secretKey = deriveCurrentKey(context, duressPassphrase);
    try {
      try {
        byte[] real = decrypt(retrieve(context, "encryption_iv"), retrieve(context, "master_secret"), secretKey);
        Arrays.fill(real, (byte) 0);
        throw new SameAsRealPassphraseException();
      } catch (BadPaddingException expected) {
        // Good: it's not the real passphrase.
      }

      byte[] iv   = generateIV();
      byte[] slot = encrypt(iv, decoyKey, secretKey);
      String gen  = Base64.encodeWithPadding(Util.getSecretBytes(16));

      if (!getSharedPreferences(context).edit()
                                        .putString(DURESS_IV, Base64.encodeWithPadding(iv))
                                        .putString(DURESS_SLOT, Base64.encodeWithPadding(slot))
                                        .putString(DURESS_GEN, gen)
                                        .commit())
      {
        throw new AssertionError("failed to save duress passphrase");
      }
      return gen;
    } finally {
      secretKey.destroy();
    }
  }

  /** Removes the duress passphrase by overwriting its slot with random bytes. */
  public static void clearDuressPassphrase(@NonNull Context context) {
    SharedPreferences.Editor editor = getSharedPreferences(context).edit();
    writeRandomDuressSlot(editor);
    if (!editor.commit()) {
      throw new AssertionError("failed to clear duress passphrase");
    }
  }

  public static AsymmetricMasterSecret getAsymmetricMasterSecret(@NonNull  Context context,
                                                                 @Nullable MasterSecret masterSecret)
  {
    try {
      byte[] djbPublicBytes   = retrieve(context, ASYMMETRIC_LOCAL_PUBLIC_DJB);
      byte[] djbPrivateBytes  = retrieve(context, ASYMMETRIC_LOCAL_PRIVATE_DJB);

      MasterCipher masterCipher  = new MasterCipher(masterSecret);
      ECPublicKey  djbPublicKey  = masterCipher.decryptPublicKey(djbPublicBytes);
      ECPrivateKey djbPrivateKey = masterCipher.decryptPrivateKey(djbPrivateBytes);

      return new AsymmetricMasterSecret(djbPublicKey, djbPrivateKey);
    } catch (InvalidKeyException ike) {
      throw new SecurityException(ike);
    }
  }

  public static AsymmetricMasterSecret generateAsymmetricMasterSecret(Context context,
                                                                      MasterSecret masterSecret)
  {
    MasterCipher masterCipher = new MasterCipher(masterSecret);
    ECKeyPair    keyPair      = ECKeyPair.generate();

    if (!getSharedPreferences(context).edit()
        .putString(ASYMMETRIC_LOCAL_PUBLIC_DJB, Base64.encodeWithPadding(masterCipher.encryptPublicKey(keyPair.getPublicKey())))
        .putString(ASYMMETRIC_LOCAL_PRIVATE_DJB, Base64.encodeWithPadding(masterCipher.encryptPrivateKey(keyPair.getPrivateKey())))
        .commit()) {
      throw new AssertionError("failed to save preferences in MasterSecretUtil");
    }

    return new AsymmetricMasterSecret(keyPair.getPublicKey(), keyPair.getPrivateKey());
  }

  public static MasterSecret generateMasterSecret(Context context, char[] passphrase) {
    byte[]       encryptionSecret = generateEncryptionSecret();
    byte[]       macSecret        = generateMacSecret();
    MasterSecret masterSecret     = new MasterSecret(encryptionSecret, macSecret);

    Arrays.fill(encryptionSecret, (byte) 0x00);
    Arrays.fill(macSecret, (byte)0x00);

    changeMasterSecretPassphrase(context, masterSecret, passphrase);

    return masterSecret;
  }

  private static byte[] retrieve(Context context, String key) {
    SharedPreferences settings = getSharedPreferences(context);
    String encodedValue        = settings.getString(key, "");

    try {
      if (encodedValue == null) return new byte[0];
      else                      return Base64.decode(encodedValue);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static String retrieve(Context context, String key, String defaultValue) {
    SharedPreferences settings = getSharedPreferences(context);
    return settings.getString(key, defaultValue);
  }

  private static boolean retrieve(Context context, String key, boolean defaultValue) {
    SharedPreferences settings = getSharedPreferences(context);
    return settings.getBoolean(key, defaultValue);
  }

  private static long retrieve(Context context, String key, long defaultValue) {
    SharedPreferences settings = getSharedPreferences(context);
    return settings.getLong(key, defaultValue);
  }

  public static long getKdfElapsedTimeMillis(Context context) {
    return retrieve(context, "kdf_elapsed", 0);
  }

  public static boolean isPassphraseInitialized(Context context) {
    return retrieve(context, "passphrase_initialized", false);
  }

  public static boolean isKeyStoreInitialized(Context context) {
    return retrieve(context, "keystore_initialized", false);
  }

  public static char[] getUnencryptedPassphrase() {
    return UNENCRYPTED_PASSPHRASE.clone();
  }

  private static boolean isUnencryptedPassphrase(char[] passphrase) {
    return Arrays.equals(UNENCRYPTED_PASSPHRASE, passphrase);
  }

  private static SecureSecretKeySpec getUnencryptedKey() {
    return new SecureSecretKeySpec(new byte[32], "AES");
  }

  private static byte[] generateEncryptionSecret() {
    try {
      KeyGenerator generator = KeyGenerator.getInstance("AES");
      generator.init(256);

      SecretKey key = generator.generateKey();
      return key.getEncoded();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] generateMacSecret() {
    try {
      KeyGenerator generator = KeyGenerator.getInstance("HmacSHA256");

      SecretKey key = generator.generateKey();
      return key.getEncoded();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] generateSalt() {
    return Util.getSecretBytes(16);
  }

  private static byte[] generateIV() {
    return Util.getSecretBytes(12);
  }

  private static byte[] encrypt(byte[] iv, byte[] data, SecretKey secretKey) {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(128, iv));
      return cipher.doFinal(data);
    } catch (GeneralSecurityException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] decrypt(byte[] iv, byte[] data, SecretKey secretKey) throws BadPaddingException {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(128, iv));
      return cipher.doFinal(data);
    } catch (BadPaddingException bpe) {
      throw bpe;
    } catch (GeneralSecurityException e) {
      throw new AssertionError(e);
    }
  }

  private static boolean hasStrongBox(final Context context) {
    return Build.VERSION.SDK_INT >= 28 &&
           context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
  }

  private static SharedPreferences getSharedPreferences(@NonNull Context context) {
    return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
  }
}
