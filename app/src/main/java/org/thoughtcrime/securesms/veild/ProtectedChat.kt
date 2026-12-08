/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.database.DatabaseObserver
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import java.util.Locale

private val TAG = Log.tag(ProtectedChatState::class.java)

private const val MAX_MESSAGES = 400L

/** What the protected chat screen shows. */
data class ProtectedChatState(
  val name: String = "",
  val color: Int = 0xFF5A5A5A.toInt(),
  val lines: List<SmallTalk.Line> = emptyList(),
  val theirDuress: Boolean = false
)

/**
 * Loads the chat as it should look right now: real messages sent before the entry's
 * [CodeWords.Entry.fakeBefore] time get made-up text from the shared seed, later ones keep their
 * real text. Code words are always shown as •••.
 */
private fun load(context: Context, recipientId: RecipientId): ProtectedChatState? {
  val entry = CodeWords.get(recipientId) ?: return null
  val recipient = Recipient.resolved(recipientId)
  val threadId = SignalDatabase.threads.getThreadIdIfExistsFor(recipientId)

  data class Raw(val outgoing: Boolean, val sent: Long, val body: String)

  val raw = ArrayList<Raw>()
  if (threadId > 0) {
    SignalDatabase.messages.getConversation(threadId, 0, MAX_MESSAGES).use { cursor ->
      val reader = MessageTable.mmsReaderFor(cursor)
      var record = reader.getNext()
      while (record != null) {
        if (!record.isUpdate && !record.isRemoteDelete) {
          raw += Raw(record.isOutgoing, record.dateSent, record.body)
        }
        record = reader.getNext()
      }
    }
  }
  raw.reverse()

  val fakeBefore = entry.fakeBefore
  val fakeTimes = raw.filter { it.sent < fakeBefore }.map { it.sent }
  val fake = SmallTalk.fakeConversation(CodeWords.seed(entry), fakeTimes)

  val lines = raw.map { r ->
    val text = if (r.sent < fakeBefore) {
      fake[r.sent] ?: ""
    } else {
      val body = r.body.ifBlank { context.getString(R.string.VeildCodeWords__attachment) }
      if (CodeWords.match(entry, body) != CodeWords.Match.NONE) CodeWords.mask(body) else body
    }
    SmallTalk.Line(r.outgoing, r.sent, text)
  }

  return ProtectedChatState(
    name = recipient.getDisplayName(context),
    color = recipient.avatarColor.colorInt(),
    lines = lines,
    theirDuress = entry.theirDuressSince > 0
  )
}

/**
 * Shown in place of the real chat while a protected chat is locked or showing made-up history.
 * Messages typed here are really sent. [onUnlocked] is called after a message that starts with a
 * clear word.
 */
@Composable
fun ProtectedChatScreen(recipientId: RecipientId, onBack: () -> Unit, onUnlocked: () -> Unit) {
  val context = LocalContext.current
  var state by remember(recipientId) { mutableStateOf<ProtectedChatState?>(null) }
  var reloadCount by remember { mutableStateOf(0) }

  LaunchedEffect(recipientId, reloadCount) {
    SignalExecutors.BOUNDED.execute {
      val loaded = try {
        load(context, recipientId)
      } catch (e: Exception) {
        Log.w(TAG, "Unable to load protected chat", e)
        null
      }
      org.signal.core.util.ThreadUtil.runOnMain {
        if (loaded == null) onUnlocked() else state = loaded
      }
    }
  }

  DisposableEffect(recipientId) {
    val observer = DatabaseObserver.Observer { org.signal.core.util.ThreadUtil.runOnMain { reloadCount++ } }
    val threadId = SignalDatabase.threads.getThreadIdIfExistsFor(recipientId)
    if (threadId > 0) {
      AppDependencies.databaseObserver.registerConversationObserver(threadId, observer)
    }
    onDispose { AppDependencies.databaseObserver.unregisterObserver(observer) }
  }

  ProtectedChatContent(
    state = state ?: ProtectedChatState(),
    onBack = onBack,
    onSend = { body ->
      SignalExecutors.BOUNDED.execute {
        val unlocked = send(context, recipientId, body)
        org.signal.core.util.ThreadUtil.runOnMain {
          if (unlocked) onUnlocked() else reloadCount++
        }
      }
    }
  )
}

/** Sends [body] for real. Returns true if it was the unlock attempt and started with a clear word. */
private fun send(context: Context, recipientId: RecipientId, body: String): Boolean {
  val entry = CodeWords.get(recipientId)
  val sentTime = System.currentTimeMillis()

  val unlocked = if (entry != null && entry.locked && !entry.attempted) {
    CodeWords.onOutgoingWhileLocked(recipientId, body, sentTime)
  } else {
    false
  }

  try {
    val recipient = Recipient.resolved(recipientId)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
    val message = OutgoingMessage.text(recipient, body, recipient.expiresInSeconds * 1000L, sentTime)
    MessageSender.send(context, message, threadId, MessageSender.SendType.SIGNAL, null, null)
  } catch (e: Exception) {
    Log.w(TAG, "Unable to send from protected chat", e)
  }
  return unlocked
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProtectedChatContent(state: ProtectedChatState, onBack: () -> Unit, onSend: (String) -> Unit) {
  var draft by remember { mutableStateOf("") }
  val listState = rememberLazyListState()
  val context = LocalContext.current

  LaunchedEffect(state.lines.size) {
    if (state.lines.isNotEmpty()) listState.scrollToItem(state.lines.size - 1)
  }

  Scaffold(
    topBar = {
      Column {
        TopAppBar(
          navigationIcon = {
            IconButton(onClick = onBack) { Icon(SignalIcons.ArrowStart.imageVector, contentDescription = null) }
          },
          title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
              InitialsAvatar(state.name, state.color, 36)
              Spacer(Modifier.width(12.dp))
              Text(state.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
          },
          actions = {
            IconButton(onClick = {}) { Icon(SignalIcons.Video.imageVector, contentDescription = null) }
            IconButton(onClick = {}) { Icon(SignalIcons.Phone.imageVector, contentDescription = null) }
          }
        )
        if (state.theirDuress) {
          Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
            Text(
              text = stringResource(R.string.VeildCodeWords__their_duress_banner, state.name),
              color = MaterialTheme.colorScheme.onErrorContainer,
              style = MaterialTheme.typography.bodyMedium,
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
          }
        }
      }
    },
    bottomBar = {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
          .fillMaxWidth()
          .navigationBarsPadding()
          .imePadding()
          .padding(8.dp)
      ) {
        OutlinedTextField(
          value = draft,
          onValueChange = { draft = it },
          placeholder = { Text(stringResource(R.string.VeildCodeWords__message_hint)) },
          shape = RoundedCornerShape(24.dp),
          colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
          ),
          modifier = Modifier.weight(1f)
        )
        IconButton(
          onClick = {
            val text = draft.trim()
            if (text.isNotEmpty()) {
              onSend(text)
              draft = ""
            }
          }
        ) {
          Icon(SignalIcons.Send.imageVector, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
      }
    }
  ) { padding ->
    LazyColumn(
      state = listState,
      verticalArrangement = Arrangement.spacedBy(4.dp),
      modifier = Modifier
        .padding(padding)
        .fillMaxSize()
        .padding(horizontal = 12.dp)
    ) {
      items(state.lines) { line -> LineBubble(context, line) }
    }
  }
}

@Composable
private fun LineBubble(context: Context, line: SmallTalk.Line) {
  val outgoing = line.outgoing
  Box(modifier = Modifier.fillMaxWidth(), contentAlignment = if (outgoing) Alignment.CenterEnd else Alignment.CenterStart) {
    Surface(
      shape = RoundedCornerShape(18.dp),
      color = if (outgoing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
      modifier = Modifier.widthIn(max = 300.dp)
    ) {
      Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        val fg = if (outgoing) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
        Text(line.body, color = fg, fontSize = 16.sp)
        Text(
          formatTime(context, line.timestamp),
          color = fg.copy(alpha = 0.7f),
          fontSize = 11.sp,
          modifier = Modifier.align(Alignment.End)
        )
      }
    }
  }
}

@Composable
private fun InitialsAvatar(name: String, color: Int, sizeDp: Int) {
  val initials = name.split(" ").filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1) }.uppercase(Locale.getDefault())
  Box(
    contentAlignment = Alignment.Center,
    modifier = Modifier
      .size(sizeDp.dp)
      .clip(CircleShape)
      .background(Color(color).copy(alpha = 0.25f))
  ) {
    Text(initials, color = Color(color), fontWeight = FontWeight.Medium, fontSize = (sizeDp / 2.6).sp)
  }
}

private fun formatTime(context: Context, timestamp: Long): String {
  val now = System.currentTimeMillis()
  return when {
    DateUtils.isToday(timestamp) -> DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_TIME)
    now - timestamp < DateUtils.WEEK_IN_MILLIS -> DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY or DateUtils.FORMAT_SHOW_TIME)
    else -> DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
  }
}
