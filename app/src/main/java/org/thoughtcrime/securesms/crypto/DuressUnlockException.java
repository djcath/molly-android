package org.thoughtcrime.securesms.crypto;

import androidx.annotation.NonNull;

/**
 * VEILD: Thrown by {@link MasterSecretUtil#getMasterSecret} when the duress passphrase was
 * entered. It extends {@link InvalidPassphraseException} so every place that only verifies the
 * real passphrase (changing it, for example) treats the duress passphrase as wrong.
 */
public class DuressUnlockException extends InvalidPassphraseException {

  private final byte[] decoyKey;

  public DuressUnlockException(@NonNull byte[] decoyKey) {
    super("duress");
    this.decoyKey = decoyKey;
  }

  public @NonNull byte[] getDecoyKey() {
    return decoyKey;
  }
}
