/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import java.util.concurrent.TimeUnit

/**
 * Security rules that Veil'd enforces on top of Molly.
 *
 * Messages may never be kept longer than [MAX_EXPIRE_SECONDS]. A timer that is off (0) or
 * longer than the maximum is replaced by the maximum. This applies to this device only:
 * contacts on standard Signal keep their copies according to their own timer.
 */
object VeildPolicy {
  @JvmField
  val MAX_EXPIRE_SECONDS: Int = TimeUnit.DAYS.toSeconds(7).toInt()

  @JvmField
  val MAX_EXPIRE_MILLIS: Long = TimeUnit.SECONDS.toMillis(MAX_EXPIRE_SECONDS.toLong())

  @JvmStatic
  fun capExpireSeconds(seconds: Int): Int = if (seconds <= 0 || seconds > MAX_EXPIRE_SECONDS) MAX_EXPIRE_SECONDS else seconds

  @JvmStatic
  fun capExpireMillis(millis: Long): Long = if (millis <= 0 || millis > MAX_EXPIRE_MILLIS) MAX_EXPIRE_MILLIS else millis
}
