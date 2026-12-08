/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.util.DynamicTheme
import java.util.Locale

/**
 * The decoy shown after the duress passphrase. It looks like the chat list and chats, but is
 * backed only by [DecoyStore]: the real database is never opened and nothing is sent. Leaving
 * the app closes it, and coming back shows the lock screen again.
 */
class DecoyActivity : AppCompatActivity() {

  companion object {
    private val TAG = Log.tag(DecoyActivity::class.java)

    @JvmStatic
    fun intent(context: Context): Intent {
      return Intent(context, DecoyActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
  }

  private var data by mutableStateOf<DecoyStore.Data?>(null)

  private val dynamicTheme = DynamicTheme()

  override fun onCreate(savedInstanceState: Bundle?) {
    // Same theme source as the lock screen (readable before unlock).
    dynamicTheme.onCreate(this)
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

    if (!DecoySession.isActive()) {
      leave()
      return
    }

    load()

    setContent {
      SignalTheme(isDarkMode = DynamicTheme.isDarkTheme(this), incognitoKeyboardEnabled = true) {
        DecoyApp(
          data = data,
          onSend = ::send,
          onExit = { moveTaskToBack(true) }
        )
      }
    }
  }

  override fun onStop() {
    super.onStop()
    if (!isChangingConfigurations) {
      // Leaving the app locks the decoy, just like the real app locks.
      DecoySession.end()
      finish()
    }
  }

  private fun leave() {
    DecoySession.end()
    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    finish()
  }

  private fun load() {
    SignalExecutors.BOUNDED.execute {
      try {
        val key = DecoySession.requireKey()
        val refreshed = DecoyStore.refresh(DecoyStore.read(this, key), contacts = null)
        DecoyStore.write(this, key, refreshed)
        runOnUiThread { data = refreshed }
      } catch (e: Exception) {
        Log.w(TAG, "Unable to open decoy", e)
        runOnUiThread { data = DecoyStore.Data.EMPTY }
      }
    }
  }

  private fun send(chatId: String, body: String) {
    val current = data ?: return
    val updated = DecoyStore.appendOutgoing(current, chatId, body)
    data = updated
    SignalExecutors.BOUNDED.execute {
      try {
        DecoyStore.write(this, DecoySession.requireKey(), updated)
      } catch (e: Exception) {
        Log.w(TAG, "Unable to save decoy message", e)
      }
    }
  }
}

@Composable
private fun DecoyApp(
  data: DecoyStore.Data?,
  onSend: (String, String) -> Unit,
  onExit: () -> Unit
) {
  var openChatId by remember { mutableStateOf<String?>(null) }
  val chat = data?.chats?.firstOrNull { it.id == openChatId }

  if (chat == null) {
    BackHandler { onExit() }
    ChatListScreen(data = data, onOpen = { openChatId = it })
  } else {
    BackHandler { openChatId = null }
    ChatScreen(chat = chat, onBack = { openChatId = null }, onSend = { onSend(chat.id, it) })
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatListScreen(data: DecoyStore.Data?, onOpen: (String) -> Unit) {
  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text(stringResource(R.string.app_name)) },
        actions = {
          IconButton(onClick = {}) { Icon(SignalIcons.Search.imageVector, contentDescription = null) }
          IconButton(onClick = {}) { Icon(SignalIcons.MoreVertical.imageVector, contentDescription = null) }
        }
      )
    }
  ) { padding ->
    val chats = data?.chats.orEmpty().sortedByDescending { it.lines.lastOrNull()?.timestamp ?: 0L }
    LazyColumn(modifier = Modifier.padding(padding).fillMaxSize()) {
      items(chats, key = { it.id }) { chat ->
        val last = chat.lines.lastOrNull()
        Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(chat.id) }
            .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
          Avatar(chat.name, chat.color, 48)
          Spacer(Modifier.width(16.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(chat.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (last != null) {
              Text(
                text = (if (last.outgoing) "You: " else "") + last.body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
              )
            }
          }
          if (last != null) {
            Spacer(Modifier.width(8.dp))
            Text(
              text = shortTime(LocalContext.current, last.timestamp),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen(chat: DecoyStore.Chat, onBack: () -> Unit, onSend: (String) -> Unit) {
  var draft by remember { mutableStateOf("") }
  val listState = rememberLazyListState()

  LaunchedEffect(chat.lines.size) {
    if (chat.lines.isNotEmpty()) listState.scrollToItem(chat.lines.size - 1)
  }

  Scaffold(
    topBar = {
      TopAppBar(
        navigationIcon = {
          IconButton(onClick = onBack) { Icon(SignalIcons.ArrowStart.imageVector, contentDescription = null) }
        },
        title = {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(chat.name, chat.color, 36)
            Spacer(Modifier.width(12.dp))
            Text(chat.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        },
        actions = {
          IconButton(onClick = {}) { Icon(SignalIcons.Video.imageVector, contentDescription = null) }
          IconButton(onClick = {}) { Icon(SignalIcons.Phone.imageVector, contentDescription = null) }
        }
      )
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
          placeholder = { Text("Message") },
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
      items(chat.lines) { line -> Bubble(line) }
    }
  }
}

@Composable
private fun Bubble(line: SmallTalk.Line) {
  val outgoing = line.outgoing
  Box(modifier = Modifier.fillMaxWidth(), contentAlignment = if (outgoing) Alignment.CenterEnd else Alignment.CenterStart) {
    Surface(
      shape = RoundedCornerShape(18.dp),
      color = if (outgoing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
      modifier = Modifier.widthIn(max = 300.dp)
    ) {
      Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(
          line.body,
          color = if (outgoing) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
          fontSize = 16.sp
        )
        Text(
          shortTime(LocalContext.current, line.timestamp),
          color = (if (outgoing) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant).copy(alpha = 0.7f),
          fontSize = 11.sp,
          modifier = Modifier.align(Alignment.End)
        )
      }
    }
  }
}

@Composable
private fun Avatar(name: String, color: Int, sizeDp: Int) {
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

private fun shortTime(context: Context, timestamp: Long): String {
  val now = System.currentTimeMillis()
  return when {
    DateUtils.isToday(timestamp) -> DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_TIME)
    now - timestamp < DateUtils.WEEK_IN_MILLIS -> DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
    else -> DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
  }
}
