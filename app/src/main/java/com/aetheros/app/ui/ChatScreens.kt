package com.aetheros.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import com.aetheros.app.R
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aetheros.app.chat.Chat
import com.aetheros.app.chat.ChatMessage
import com.aetheros.app.chat.ChatStore
import com.aetheros.app.chat.CommandRouter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatsScreen(
    store: ChatStore,
    onOpenChat: (String) -> Unit,
    onVoiceCall: (String) -> Unit,
) {
    var chats by remember { mutableStateOf(store.loadChats()) }
    Scaffold(
        topBar = { TopAppBar(title = { Text("AETHER-OS") }) },
        floatingActionButton = {
            FloatingActionButton(onClick = {
                val chat = store.createChat()
                chats = store.loadChats()
                onOpenChat(chat.id)
            }) {
                Icon(Icons.Filled.Add, contentDescription = "Nayi chat")
            }
        },
    ) { padding ->
        if (chats.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Koi chat nahi",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Scaffold
        }
        LazyColumn(modifier = Modifier.padding(padding)) {
            items(chats, key = { it.id }) { chat ->
                ChatRow(
                    chat = chat,
                    onClick = { onOpenChat(chat.id) },
                    onLongClick = {
                        store.deleteChat(chat.id)
                        chats = store.loadChats()
                    },
                    onVoiceCall = { onVoiceCall(chat.id) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(
    chat: Chat,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onVoiceCall: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                chat.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val last = chat.messages.lastOrNull()
            if (last != null) {
                Text(
                    last.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    SimpleDateFormat("d MMM, h:mm a", Locale.getDefault())
                        .format(Date(last.tsMs)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onVoiceCall) {
            Image(
                painter = painterResource(R.drawable.ic_aether_logo),
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    store: ChatStore,
    router: CommandRouter,
    chatId: String,
    onBack: () -> Unit,
    onVoiceCall: () -> Unit,
) {
    var chat by remember(chatId) {
        mutableStateOf(store.loadChats().firstOrNull { it.id == chatId })
    }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val messages = chat?.messages ?: emptyList()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        chat?.title ?: "Chat",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Wapas",
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onVoiceCall) {
                        Image(
                            painter = painterResource(R.drawable.ic_aether_logo),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                            )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(messages) { message -> MessageBubble(message) }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Likhen ya bolen") },
                    maxLines = 4,
                )
                IconButton(
                    enabled = input.isNotBlank() && !busy,
                    onClick = {
                        val text = input.trim()
                        input = ""
                        busy = true
                        scope.launch {
                            chat = store.appendMessage(
                                chatId,
                                ChatMessage(
                                    fromUser = true,
                                    text = router.redactForStorage(text),
                                    tsMs = System.currentTimeMillis(),
                                ),
                            )
                            val reply = router.handle(
                                text,
                                fromVoice = false,
                                speakerVerified = null,
                            )
                            chat = store.appendMessage(
                                chatId,
                                ChatMessage(
                                    fromUser = false,
                                    text = reply.text,
                                    tsMs = System.currentTimeMillis(),
                                ),
                            )
                            busy = false
                        }
                    },
                    modifier = Modifier.size(56.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Bhejen",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.fromUser) {
            Arrangement.End
        } else {
            Arrangement.Start
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.82f)
                .clip(RoundedCornerShape(18.dp))
                .background(
                    if (message.fromUser) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                message.text,
                color = if (message.fromUser) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}
