/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.signal.core.util.Util
import org.signal.core.util.logging.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The decoy history, kept in one encrypted file that is completely separate from the real
 * database.
 *
 * The file always exists and is always [FILE_SIZE] bytes. Until a duress passphrase is set it
 * holds random bytes, so its presence and size reveal nothing. It is encrypted with the decoy
 * key (AES-256-GCM), which is only available after entering the duress passphrase, or in a
 * normal session (where it's kept inside the real encrypted store).
 */
object DecoyStore {

  private val TAG = Log.tag(DecoyStore::class.java)

  private const val FILE_NAME = "veild_aux.bin"
  private const val FILE_SIZE = 256 * 1024
  private const val IV_SIZE = 12
  private const val TAG_SIZE = 16
  private const val PLAINTEXT_SIZE = FILE_SIZE - IV_SIZE - TAG_SIZE

  /** Keep everything inside the 7-day message limit. */
  private val HISTORY_WINDOW_MILLIS = TimeUnit.HOURS.toMillis(6 * 24 + 18)

  private const val MAX_CHATS = 20
  private const val MAX_LINES_PER_CHAT = 40

  data class Chat(
    val id: String,
    val name: String,
    val color: Int,
    val targetSize: Int,
    val lines: List<SmallTalk.Line>
  )

  data class Data(val chats: List<Chat>) {
    companion object {
      val EMPTY = Data(emptyList())
    }
  }

  /** A real contact's name and colour, captured during a normal session. */
  data class ContactSnapshot(val id: String, val name: String, val color: Int)

  private fun file(context: Context) = File(context.filesDir, FILE_NAME)

  /** Creates the random placeholder file if it doesn't exist yet. */
  @JvmStatic
  fun ensureFile(context: Context) {
    val f = file(context)
    if (!f.exists() || f.length() != FILE_SIZE.toLong()) {
      writeRaw(context, Util.getSecretBytes(FILE_SIZE))
    }
  }

  /** Overwrites the file with random bytes (used when the duress passphrase is removed). */
  @JvmStatic
  fun wipe(context: Context) {
    writeRaw(context, Util.getSecretBytes(FILE_SIZE))
  }

  @Synchronized
  fun read(context: Context, key: ByteArray): Data {
    val raw = try {
      file(context).readBytes()
    } catch (e: Exception) {
      Log.w(TAG, "Unable to read decoy file", e)
      return Data.EMPTY
    }
    if (raw.size != FILE_SIZE) return Data.EMPTY

    return try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_SIZE * 8, raw, 0, IV_SIZE))
      val plain = cipher.doFinal(raw, IV_SIZE, raw.size - IV_SIZE)
      val len = ByteBuffer.wrap(plain, 0, 4).int
      if (len <= 0 || len > plain.size - 4) return Data.EMPTY
      fromJson(JSONObject(String(plain, 4, len, Charsets.UTF_8)))
    } catch (e: AEADBadTagException) {
      // Never written with this key yet (still random bytes).
      Data.EMPTY
    } catch (e: Exception) {
      Log.w(TAG, "Unable to decode decoy file", e)
      Data.EMPTY
    }
  }

  @Synchronized
  fun write(context: Context, key: ByteArray, data: Data) {
    var trimmed = data.copy(chats = data.chats.take(MAX_CHATS).map { it.copy(lines = it.lines.takeLast(MAX_LINES_PER_CHAT)) })
    var json = toJson(trimmed).toString().toByteArray(Charsets.UTF_8)
    while (json.size > PLAINTEXT_SIZE - 4 && trimmed.chats.isNotEmpty()) {
      trimmed = trimmed.copy(chats = trimmed.chats.dropLast(1))
      json = toJson(trimmed).toString().toByteArray(Charsets.UTF_8)
    }

    // Length + JSON + random padding, so the file size never changes.
    val plain = Util.getSecretBytes(PLAINTEXT_SIZE)
    ByteBuffer.wrap(plain, 0, 4).putInt(json.size)
    System.arraycopy(json, 0, plain, 4, json.size)

    val iv = Util.getSecretBytes(IV_SIZE)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_SIZE * 8, iv))
    val sealed = cipher.doFinal(plain)

    writeRaw(context, iv + sealed)
  }

  /**
   * Brings the decoy in line with [contacts] (when given) and tops every chat up to its fixed
   * size with fresh small talk inside the 7-day window.
   */
  fun refresh(data: Data, contacts: List<ContactSnapshot>?, now: Long = System.currentTimeMillis()): Data {
    val windowStart = now - HISTORY_WINDOW_MILLIS
    val windowEnd = now - TimeUnit.MINUTES.toMillis(5)

    val byId = data.chats.associateBy { it.id }
    val base: List<Chat> = contacts?.take(MAX_CHATS)?.map { c ->
      val old = byId[c.id]
      old?.copy(name = c.name, color = c.color) ?: Chat(c.id, c.name, c.color, SmallTalk.newTargetSize(), emptyList())
    } ?: data.chats

    return Data(
      base.map { chat ->
        chat.copy(lines = SmallTalk.fill(chat.lines, chat.targetSize, windowStart, windowEnd))
      }
    )
  }

  /** Records a message "sent" from the decoy. It is never transmitted. */
  fun appendOutgoing(data: Data, chatId: String, body: String, now: Long = System.currentTimeMillis()): Data {
    return data.copy(
      chats = data.chats.map { chat ->
        if (chat.id == chatId) chat.copy(lines = chat.lines + SmallTalk.Line(true, now, body)) else chat
      }
    )
  }

  private fun writeRaw(context: Context, bytes: ByteArray) {
    val f = file(context)
    val tmp = File(f.parentFile, "$FILE_NAME.tmp")
    FileOutputStream(tmp).use {
      it.write(bytes)
      it.fd.sync()
    }
    if (!tmp.renameTo(f)) {
      f.delete()
      tmp.renameTo(f)
    }
  }

  private fun toJson(data: Data): JSONObject {
    val chats = JSONArray()
    for (chat in data.chats) {
      val lines = JSONArray()
      for (l in chat.lines) {
        lines.put(JSONObject().put("o", l.outgoing).put("t", l.timestamp).put("b", l.body))
      }
      chats.put(
        JSONObject()
          .put("id", chat.id)
          .put("n", chat.name)
          .put("c", chat.color)
          .put("s", chat.targetSize)
          .put("l", lines)
      )
    }
    return JSONObject().put("v", 1).put("chats", chats)
  }

  private fun fromJson(json: JSONObject): Data {
    val chats = json.optJSONArray("chats") ?: return Data.EMPTY
    val out = ArrayList<Chat>(chats.length())
    for (i in 0 until chats.length()) {
      val c = chats.getJSONObject(i)
      val lines = c.optJSONArray("l") ?: JSONArray()
      val parsed = ArrayList<SmallTalk.Line>(lines.length())
      for (j in 0 until lines.length()) {
        val l = lines.getJSONObject(j)
        parsed += SmallTalk.Line(l.getBoolean("o"), l.getLong("t"), l.getString("b"))
      }
      out += Chat(c.getString("id"), c.getString("n"), c.getInt("c"), c.optInt("s", 20), parsed)
    }
    return Data(out)
  }
}
