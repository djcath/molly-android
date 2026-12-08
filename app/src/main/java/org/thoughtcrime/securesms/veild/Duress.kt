/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import android.content.Context
import androidx.annotation.WorkerThread
import org.signal.core.util.Base64
import org.signal.core.util.Util
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.crypto.MasterSecretUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import java.util.Arrays

/**
 * The duress passphrase, as managed from a normal (real) session.
 *
 * Setting it stores a random decoy key in two places: wrapped by the duress passphrase in the
 * lock-screen slot, and inside the real encrypted store so normal sessions can keep the decoy's
 * contact list up to date.
 */
object DuressManager {

  private val TAG = Log.tag(DuressManager::class.java)

  private const val SNAPSHOT_CONTACTS = 15

  /** Call at app start, before unlock. Creates the always-present placeholders. */
  @JvmStatic
  fun ensurePlaceholders(context: Context) {
    MasterSecretUtil.ensureDuressSlot(context)
    DecoyStore.ensureFile(context)
  }

  /** True if a duress passphrase is set and still valid for the current passphrase. */
  @JvmStatic
  fun isEnabled(context: Context): Boolean {
    val gen = SignalStore.molly.veildDuressGen
    return gen.isNotEmpty() && SignalStore.molly.veildDecoyKey.isNotEmpty() && gen == MasterSecretUtil.getDuressGeneration(context)
  }

  @WorkerThread
  @JvmStatic
  @Throws(MasterSecretUtil.SameAsRealPassphraseException::class, org.thoughtcrime.securesms.crypto.UnrecoverableKeyException::class)
  fun enable(context: Context, duressPassphrase: CharArray) {
    val key = Util.getSecretBytes(32)
    try {
      val gen = MasterSecretUtil.setDuressPassphrase(context, duressPassphrase, key)
      SignalStore.molly.veildDecoyKey = Base64.encodeWithPadding(key)
      SignalStore.molly.veildDuressGen = gen
      // A new key means a fresh decoy history.
      DecoyStore.write(context, key, DecoyStore.refresh(DecoyStore.Data.EMPTY, loadContacts(context)))
    } finally {
      Arrays.fill(key, 0)
    }
  }

  @WorkerThread
  @JvmStatic
  fun disable(context: Context) {
    MasterSecretUtil.clearDuressPassphrase(context)
    SignalStore.molly.veildDecoyKey = ""
    SignalStore.molly.veildDuressGen = ""
    DecoyStore.wipe(context)
  }

  /**
   * Called after a normal unlock: copies the current contact names into the decoy and tops up
   * its small talk. If the passphrase was changed since the duress passphrase was set, the
   * duress passphrase no longer works, so the stale key is dropped.
   */
  @WorkerThread
  @JvmStatic
  fun refreshFromRealSession(context: Context) {
    try {
      val encodedKey = SignalStore.molly.veildDecoyKey
      if (encodedKey.isEmpty()) return

      if (!isEnabled(context)) {
        Log.i(TAG, "Duress passphrase was reset by a passphrase change")
        SignalStore.molly.veildDecoyKey = ""
        SignalStore.molly.veildDuressGen = ""
        DecoyStore.wipe(context)
        return
      }

      val key = Base64.decode(encodedKey)
      try {
        val current = DecoyStore.read(context, key)
        DecoyStore.write(context, key, DecoyStore.refresh(current, loadContacts(context)))
      } finally {
        Arrays.fill(key, 0)
      }
    } catch (e: Exception) {
      Log.w(TAG, "Unable to refresh decoy", e)
    }
  }

  /** The most recent one-to-one chats, by display name and avatar colour. */
  @WorkerThread
  private fun loadContacts(context: Context): List<DecoyStore.ContactSnapshot> {
    val out = ArrayList<DecoyStore.ContactSnapshot>()
    SignalDatabase.threads.getRecentConversationList(
      limit = SNAPSHOT_CONTACTS,
      includeInactiveGroups = false,
      individualsOnly = true,
      groupsOnly = false,
      hideV1Groups = true,
      hideSms = true,
      hideSelf = true
    ).use { cursor ->
      val reader = SignalDatabase.threads.readerFor(cursor)
      var record = reader.getNext()
      while (record != null) {
        val recipient = Recipient.resolved(record.recipient.id)
        out += DecoyStore.ContactSnapshot(
          id = recipient.id.serialize(),
          name = recipient.getDisplayName(context),
          color = recipient.avatarColor.colorInt()
        )
        record = reader.getNext()
      }
    }
    return out
  }
}

/**
 * The decoy key while the decoy is open. Lives only in memory and is wiped when the decoy
 * closes.
 */
object DecoySession {

  @Volatile
  private var key: ByteArray? = null

  @JvmStatic
  fun start(decoyKey: ByteArray) {
    end()
    key = decoyKey.copyOf()
  }

  @JvmStatic
  fun isActive(): Boolean = key != null

  fun requireKey(): ByteArray = key ?: throw IllegalStateException("Decoy not open")

  @JvmStatic
  fun end() {
    key?.let { Arrays.fill(it, 0) }
    key = null
  }
}
