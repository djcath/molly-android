/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import org.json.JSONArray
import org.json.JSONObject
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.security.MessageDigest
import java.util.Locale

/**
 * Code words for a one-to-one chat, as in VeilX.
 *
 * Both people agree the same words in person and enter them on their own phones:
 *  - 1 to 5 clear words: starting the first message after the chat locks with one unlocks it.
 *  - 1 duress word: starting a message with it warns the other person, and both phones show
 *    the same made-up history until a clear word is used again.
 *
 * A protected chat locks whenever you leave it. While locked it shows made-up history and
 * whatever you send is sent for real. A message starting with a clear word unlocks it. A
 * duress word, a wrong word or no word all look the same on your phone: the chat stays on the
 * made-up history. Only the duress word warns the other person.
 *
 * Code words travel inside ordinary Signal messages, so this only works between two Veil'd
 * users. The word is shown as ••• on the receiving phone.
 */
object CodeWords {

  private val TAG = Log.tag(CodeWords::class.java)

  const val MIN_LENGTH = 4
  const val MAX_CLEAR = 5
  const val MASK = "•••"

  enum class Match { CLEAR, DURESS, NONE }

  data class Entry(
    val clear: List<String>,
    val duress: String,
    /** Locked since you last left the chat. */
    val locked: Boolean = true,
    /** The first message since the chat locked has been sent (only that one can unlock it). */
    val attempted: Boolean = false,
    /** Sent time from which this phone's own unlock attempt left the chat on made-up history. */
    val ownFakeSince: Long = 0,
    /** Sent time of the contact's duress message, or 0. */
    val theirDuressSince: Long = 0
  ) {
    /**
     * Messages sent before this time show made-up text; later ones show their real text.
     * [Long.MAX_VALUE] means everything is made up (locked, nothing sent yet). 0 means the real
     * chat is shown.
     */
    val fakeBefore: Long
      get() {
        val candidates = listOfNotNull(
          if (locked && ownFakeSince == 0L) Long.MAX_VALUE else null,
          ownFakeSince.takeIf { it > 0 },
          theirDuressSince.takeIf { it > 0 }
        )
        return candidates.minOrNull() ?: 0L
      }
  }

  private val lock = Any()

  /** Normalises a word for comparison. */
  fun normalize(word: String): String = word.trim().lowercase(Locale.ROOT)

  /** A valid code word: one word of letters, at least [MIN_LENGTH] long. */
  fun isValidWord(word: String): Boolean {
    val w = normalize(word)
    return w.length >= MIN_LENGTH && w.all { it.isLetter() }
  }

  /** The first word of a message, without trailing punctuation. */
  fun firstWord(body: String): String {
    val first = body.trimStart().takeWhile { !it.isWhitespace() }
    return normalize(first.trimEnd { !it.isLetter() })
  }

  // ---- Storage (inside the encrypted store) ----

  private fun loadAll(): MutableMap<String, Entry> {
    val raw = SignalStore.molly.veildCodeWords
    if (raw.isEmpty()) return mutableMapOf()
    return try {
      val json = JSONObject(raw)
      val out = mutableMapOf<String, Entry>()
      for (key in json.keys()) {
        val e = json.getJSONObject(key)
        val clearJson = e.getJSONArray("c")
        out[key] = Entry(
          clear = (0 until clearJson.length()).map { clearJson.getString(it) },
          duress = e.getString("d"),
          locked = e.optBoolean("l", true),
          attempted = e.optBoolean("a", false),
          ownFakeSince = e.optLong("o", 0),
          theirDuressSince = e.optLong("t", 0)
        )
      }
      out
    } catch (e: Exception) {
      Log.w(TAG, "Unreadable code words", e)
      mutableMapOf()
    }
  }

  private fun saveAll(all: Map<String, Entry>) {
    val json = JSONObject()
    for ((key, e) in all) {
      json.put(
        key,
        JSONObject()
          .put("c", JSONArray(e.clear))
          .put("d", e.duress)
          .put("l", e.locked)
          .put("a", e.attempted)
          .put("o", e.ownFakeSince)
          .put("t", e.theirDuressSince)
      )
    }
    SignalStore.molly.veildCodeWords = json.toString()
  }

  private fun update(id: RecipientId, block: (Entry) -> Entry?): Entry? = synchronized(lock) {
    val all = loadAll()
    val key = id.serialize()
    val current = all[key] ?: return null
    val next = block(current)
    if (next == null) all.remove(key) else all[key] = next
    saveAll(all)
    next
  }

  @JvmStatic
  fun get(id: RecipientId): Entry? = synchronized(lock) { loadAll()[id.serialize()] }

  @JvmStatic
  fun isProtected(id: RecipientId): Boolean = get(id) != null

  /** Saves new words. The chat starts locked, with no duress active. */
  fun set(id: RecipientId, clear: List<String>, duress: String) = synchronized(lock) {
    val all = loadAll()
    all[id.serialize()] = Entry(clear.map(::normalize).distinct(), normalize(duress), locked = true)
    saveAll(all)
  }

  fun remove(id: RecipientId) = synchronized(lock) {
    val all = loadAll()
    all.remove(id.serialize())
    saveAll(all)
  }

  /** Locks the chat when you leave it. Any active made-up history stays. */
  @JvmStatic
  fun lock(id: RecipientId) {
    update(id) { it.copy(locked = true, attempted = false) }
  }

  /** Locks every protected chat (when the app locks). */
  @JvmStatic
  fun lockAll() = synchronized(lock) {
    val all = loadAll()
    if (all.values.any { !it.locked || it.attempted }) {
      saveAll(all.mapValues { it.value.copy(locked = true, attempted = false) })
    }
  }

  fun match(entry: Entry, body: String): Match {
    val w = firstWord(body)
    return when {
      w.isEmpty() -> Match.NONE
      w == entry.duress -> Match.DURESS
      w in entry.clear -> Match.CLEAR
      else -> Match.NONE
    }
  }

  /**
   * Your first message after the chat locked. Returns true if the chat is now unlocked (a
   * clear word). The duress word, a wrong word and no word look identical on this phone.
   */
  fun onOutgoingWhileLocked(id: RecipientId, body: String, sentTime: Long): Boolean {
    var unlocked = false
    update(id) { e ->
      when (match(e, body)) {
        Match.CLEAR -> {
          unlocked = true
          e.copy(locked = false, attempted = true, ownFakeSince = 0)
        }
        Match.DURESS, Match.NONE -> {
          e.copy(attempted = true, ownFakeSince = if (e.ownFakeSince > 0) e.ownFakeSince else sentTime)
        }
      }
    }
    return unlocked
  }

  /**
   * An incoming message from [id]. Returns what it started with and the body to store, with the
   * code word replaced by [MASK].
   */
  fun onIncoming(id: RecipientId, body: String, sentTime: Long): Pair<Match, String> {
    val entry = get(id) ?: return Match.NONE to body
    val m = match(entry, body)
    when (m) {
      Match.CLEAR -> update(id) { it.copy(theirDuressSince = 0) }
      Match.DURESS -> update(id) { if (it.theirDuressSince > 0) it else it.copy(theirDuressSince = sentTime) }
      Match.NONE -> return m to body
    }
    return m to mask(body)
  }

  /** Replaces the first word with [MASK]. */
  fun mask(body: String): String {
    val leading = body.length - body.trimStart().length
    val rest = body.substring(leading)
    val wordEnd = rest.indexOfFirst { it.isWhitespace() }.let { if (it < 0) rest.length else it }
    val word = rest.substring(0, wordEnd)
    val trailingPunct = word.takeLastWhile { !it.isLetter() }
    return body.substring(0, leading) + MASK + trailingPunct + rest.substring(wordEnd)
  }

  /**
   * The seed for this chat's made-up history. It depends only on the agreed words, so both
   * phones produce exactly the same made-up conversation.
   */
  fun seed(entry: Entry): ByteArray {
    val material = "veild-codewords-v1|" + entry.clear.map(::normalize).sorted().joinToString(",") + "|" + normalize(entry.duress)
    return MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
  }
}

/** Alerts shown on this phone when a contact uses their duress word. */
object CodeWordAlerts {

  private const val NOTIFICATION_ID_BASE = 0x7EED0000

  @JvmStatic
  fun showTheirDuress(context: android.content.Context, recipient: org.thoughtcrime.securesms.recipients.Recipient) {
    try {
      val name = recipient.getDisplayName(context)
      val open = android.app.PendingIntent.getActivity(
        context,
        0,
        android.content.Intent(context, org.thoughtcrime.securesms.MainActivity::class.java)
          .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
      )
      val notification = androidx.core.app.NotificationCompat.Builder(context, org.thoughtcrime.securesms.notifications.NotificationChannels.getInstance().APP_ALERTS)
        .setSmallIcon(org.thoughtcrime.securesms.R.drawable.ic_notification)
        .setContentTitle(context.getString(org.thoughtcrime.securesms.R.string.VeildCodeWords__their_duress_title, name))
        .setContentText(context.getString(org.thoughtcrime.securesms.R.string.VeildCodeWords__their_duress_text))
        .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(context.getString(org.thoughtcrime.securesms.R.string.VeildCodeWords__their_duress_text)))
        .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
        .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PRIVATE)
        .setContentIntent(open)
        .setAutoCancel(true)
        .build()
      androidx.core.app.NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_BASE + (recipient.id.toLong() and 0xFFFF).toInt(), notification)
    } catch (e: SecurityException) {
      Log.w("CodeWordAlerts", "No permission to post the duress alert", e)
    } catch (e: Exception) {
      Log.w("CodeWordAlerts", "Unable to post the duress alert", e)
    }
  }
}
