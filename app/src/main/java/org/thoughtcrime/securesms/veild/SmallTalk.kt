/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Random
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min

/**
 * Generates harmless, random small talk for the decoy history.
 *
 * Every conversation is assembled at random from phrase pieces with a fresh [SecureRandom],
 * so no two chats (and no two installs) get the same history. Nothing here is seeded from
 * real data.
 */
object SmallTalk {

  data class Line(val outgoing: Boolean, val timestamp: Long, val body: String)

  private val secure = Generator(SecureRandom())

  /**
   * Tops up [existing] to [targetSize] with new episodes placed at random times in the
   * window [windowStart, windowEnd], drops anything older than [windowStart], and returns
   * the history sorted by time.
   */
  fun fill(existing: List<Line>, targetSize: Int, windowStart: Long, windowEnd: Long): List<Line> =
    synchronized(secure) { secure.fill(existing, targetSize, windowStart, windowEnd) }

  /** Each chat gets its own fixed history size. */
  fun newTargetSize(): Int = synchronized(secure) { secure.newTargetSize() }

  /** Messages further apart than this start a new small-talk exchange. */
  private const val EPISODE_GAP_MILLIS = 45 * 60_000L

  /**
   * Made-up text for each real message, keyed by its sent time. Driven only by [seed] and the
   * sent times, so two phones with the same seed and messages produce the same conversation.
   */
  fun fakeConversation(seed: ByteArray, sentTimes: List<Long>): Map<Long, String> {
    val sorted = sentTimes.distinct().sorted()
    val out = HashMap<Long, String>(sorted.size)
    var i = 0
    while (i < sorted.size) {
      var j = i + 1
      while (j < sorted.size && sorted[j] - sorted[j - 1] < EPISODE_GAP_MILLIS) j++
      val episode = sorted.subList(i, j)
      val gen = Generator(Random(seedFor(seed, episode.first())))
      val lines = gen.scriptLines(episode.size)
      episode.forEachIndexed { k, t -> out[t] = lines[k] }
      i = j
    }
    return out
  }

  private fun seedFor(seed: ByteArray, time: Long): Long {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(seed, "HmacSHA256"))
    val digest = mac.doFinal(ByteBuffer.allocate(8).putLong(time).array())
    return ByteBuffer.wrap(digest, 0, 8).long
  }
}

/** All the phrase logic, driven by the given [random]. */
private class Generator(private val random: Random) {

  private fun <T> List<T>.pick(): T = this[random.nextInt(size)]
  private fun chance(percent: Int): Boolean = random.nextInt(100) < percent
  private fun between(from: Int, until: Int): Int = from + random.nextInt(until - from)

  // ---- Phrase banks ----

  private val greetings = listOf("Hey", "Hey!", "Hi", "Morning", "Morning!", "Hey hey", "Hiya", "Yo", "G'day", "Afternoon")
  private val howAreYou = listOf("how's things?", "how are you going?", "how's your week been?", "what are you up to?", "how's your day?", "all good?", "how was your weekend?")
  private val fine = listOf("Not bad thanks", "Pretty good", "Yeah good", "All good here", "Can't complain", "Busy but good", "Tired but alright", "Good thanks, you?", "Yeah not too bad")
  private val days = listOf("Saturday", "Sunday", "Friday", "tomorrow", "this arvo", "tonight", "on the weekend", "next week", "Thursday")
  private val times = listOf("10ish", "about 11", "after lunch", "around 2", "3", "5:30", "after work", "first thing", "6ish")
  private val foods = listOf("pizza", "Thai", "a burger", "sushi", "a roast", "dumplings", "fish and chips", "pasta", "a curry", "tacos", "a toastie")
  private val places = listOf("the shops", "Bunnings", "the beach", "the park", "Mum's", "the gym", "the market", "the café near the station", "Kmart", "the servo")
  private val weather = listOf("Stinking hot today", "Pouring here", "So windy", "Finally some sun", "Freezing this morning", "Weird weather", "Nice day for it", "Looks like rain later")
  private val chores = listOf("washing", "mowing the lawn", "groceries", "cleaning the car", "sorting the garage", "the dishes", "fixing the fence", "meal prep", "vacuuming")
  private val shows = listOf("that cooking show", "the new season", "a documentary", "some old movie", "the footy", "the cricket", "a crime series", "reruns")
  private val acks = listOf("Haha yeah", "Yeah fair", "True", "Nice", "Sounds good", "Ok cool", "Fair enough", "Ha", "Yep", "Same", "Oh nice", "Lol", "👍", "😂", "Classic")
  private val byes = listOf("Talk later", "Catch ya", "See ya", "Have a good one", "Chat soon", "Night", "Enjoy", "👋", "Later")
  private val thanks = listOf("Thanks!", "Cheers", "Legend", "Thanks heaps", "Cheers mate", "Ta")
  private val reactions = listOf("Ha nice", "Sounds like a plan", "Oh no", "Ugh", "Lucky", "Fair", "Good stuff", "Haha classic", "Oh really?")

  private fun g(): String = greetings.pick()

  // Each topic returns lines spoken by alternating people, starting with whoever opens.
  private val topics: List<() -> List<String>> = listOf(
    {
      listOf(
        "${g()} ${howAreYou.pick()}",
        fine.pick() + if (chance(50)) ". You?" else "",
        if (chance(50)) "Yeah good, just ${chores.pick()}" else "Same old. ${weather.pick()}",
        acks.pick()
      )
    },
    {
      listOf(
        "Are you around ${days.pick()}?",
        if (chance(60)) "Should be, what's up?" else "Maybe, depends on ${chores.pick()} haha",
        "Was thinking of grabbing ${foods.pick()}",
        listOf("I'm in", "Yeah keen", "Sounds good, what time?", "Could do").pick(),
        "${times.pick()}?",
        listOf("Perfect", "Works for me", "See you then", "👍").pick()
      )
    },
    {
      listOf(
        weather.pick(),
        listOf("Tell me about it", "Same here", "Ugh yeah", "Really? It's fine here").pick(),
        if (chance(50)) "Was meant to go to ${places.pick()}" else "Staying in I think",
        reactions.pick()
      )
    },
    {
      listOf(
        "Did you end up watching ${shows.pick()}?",
        listOf("Yeah, pretty good", "Not yet", "Fell asleep halfway lol", "Started it, it's ok").pick(),
        listOf("Worth it?", "No spoilers!", "I'll give it a go", "Ha same").pick(),
        listOf("Yeah stick with it", "Eh, it's alright", "Haha I won't", "Let me know what you think").pick()
      )
    },
    {
      listOf(
        "Heading to ${places.pick()}, need anything?",
        if (chance(50)) "Could you grab some milk?" else "All good thanks",
        if (chance(50)) "No worries" else acks.pick(),
        thanks.pick()
      )
    },
    {
      listOf(
        "Running a bit late sorry",
        listOf("No stress", "All good", "No rush", "How long?").pick(),
        "${between(5, 20)} mins",
        acks.pick()
      )
    },
    {
      listOf(
        "Ate way too much ${foods.pick()} 😅",
        reactions.pick(),
        "Never again haha",
        listOf("Until next week", "Sure", "Haha yeah right").pick()
      )
    },
    {
      listOf(
        "What are you up to ${days.pick()}?",
        "Not much, ${chores.pick()} probably",
        "Living the dream",
        "Haha always",
        if (chance(40)) "Let's catch up soon" else byes.pick()
      )
    },
    {
      listOf(
        "Happy Friday!",
        listOf("Finally", "Feels like it took forever", "Thank god", "🙌").pick(),
        "Any plans?",
        listOf("Sleep", "Not really", "Might head to ${places.pick()}", "Just a quiet one").pick(),
        reactions.pick()
      )
    },
    {
      listOf(
        "Thanks for ${listOf("yesterday", "the other night", "dinner", "helping out", "the lift").pick()}",
        listOf("Anytime", "No worries at all", "Was fun", "All good!").pick(),
        if (chance(50)) "We should do it again" else "😊",
        if (chance(50)) "Definitely" else acks.pick()
      )
    }
  )

  /** One short exchange, as alternating lines starting with a random speaker. */
  private fun episode(startTime: Long, maxLines: Int): List<SmallTalk.Line> {
    val lines = topics.pick().invoke()
    var outgoing = random.nextBoolean()
    var t = startTime
    val count = min(lines.size, max(1, maxLines))
    val out = ArrayList<SmallTalk.Line>(count + 1)
    for (i in 0 until count) {
      out += SmallTalk.Line(outgoing, t, casual(lines[i]))
      // Sometimes the same person sends two messages in a row.
      if (chance(12) && out.size < count) {
        t += between(5_000, 40_000)
        out += SmallTalk.Line(outgoing, t, acks.pick())
      }
      outgoing = !outgoing
      t += between(20_000, 6 * 60_000)
    }
    if (chance(25)) out += SmallTalk.Line(outgoing, t, byes.pick())
    return out
  }

  /** Randomly varies capitalisation and punctuation so lines don't look templated. */
  private fun casual(text: String): String {
    var s = text
    if (s.isNotEmpty() && chance(25)) s = s.replaceFirstChar { it.lowercase() }
    if (s.endsWith("!") && chance(30)) s = s.dropLast(1)
    if (chance(8)) s += listOf(" haha", " lol", " 🙂", "!").pick()
    return s
  }

  fun fill(existing: List<SmallTalk.Line>, targetSize: Int, windowStart: Long, windowEnd: Long): List<SmallTalk.Line> {
    val kept = existing.filter { it.timestamp >= windowStart }.toMutableList()
    val span = max(1L, windowEnd - windowStart - 30 * 60_000L)
    var guard = 0
    while (kept.size < targetSize && guard++ < 50) {
      val start = windowStart + (random.nextDouble() * span).toLong()
      kept += episode(start, targetSize - kept.size).filter { it.timestamp < windowEnd }
    }
    return kept.sortedBy { it.timestamp }.takeLast(max(targetSize, existing.size))
  }

  fun newTargetSize(): Int = between(12, 31)

  /** [count] lines of continuous small talk, for a fake version of a real exchange. */
  fun scriptLines(count: Int): List<String> {
    val out = ArrayList<String>(count)
    while (out.size < count) {
      val lines = topics.pick().invoke()
      for (l in lines) {
        if (out.size >= count) break
        out += casual(l)
      }
      if (out.size < count && chance(40)) out += byes.pick()
    }
    return out
  }
}
