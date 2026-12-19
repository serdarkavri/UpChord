package com.serdarkavri.upchord.ui.room

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.playback.room.ListenRoomManager
import com.serdarkavri.upchord.playback.room.ListenRoomUiState
import com.serdarkavri.upchord.playback.room.MAX_CHAT_MESSAGE_LENGTH
import com.serdarkavri.upchord.playback.room.MAX_ROOM_MEMBERS
import com.serdarkavri.upchord.playback.room.RoomChatMessage
import com.serdarkavri.upchord.playback.room.RoomCodeCodec
import com.serdarkavri.upchord.playback.room.RoomConnectionState
import com.serdarkavri.upchord.playback.room.RoomHandleCodec
import com.serdarkavri.upchord.playback.room.FriendStatus
import com.serdarkavri.upchord.playback.room.RoomRole
import com.serdarkavri.upchord.playback.room.SocialManager
import com.serdarkavri.upchord.playback.room.SocialUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val QUICK_REACTIONS = listOf("🔥", "❤️", "🎵", "👏", "🙌")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListenRoomSheet(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val uiState by ListenRoomManager.uiState.collectAsStateWithLifecycle()
    val socialState by SocialManager.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(context) { SocialManager.initialize(context) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var idleTab by remember { mutableIntStateOf(0) } // 0 = Create, 1 = Join
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Room, 1 = Chat
    var usernameInput by remember(uiState.localDisplayName) { mutableStateOf(uiState.localDisplayName) }
    var joinCode by remember { mutableStateOf("") }

    LaunchedEffect(uiState.isActive, activeTab) {
        ListenRoomManager.setChatTabVisible(uiState.isActive && activeTab == 1)
    }
    DisposableEffect(Unit) {
        onDispose { ListenRoomManager.setChatTabVisible(false) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Groups,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.room_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (uiState.localHandle.isNotBlank()) {
                            uiState.localHandle
                        } else {
                            stringResource(R.string.room_subtitle, MAX_ROOM_MEMBERS)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // Error banner
            uiState.errorKey?.let { key ->
                val errorText = when (key) {
                    "room_full" -> stringResource(R.string.room_error_full, MAX_ROOM_MEMBERS)
                    "invalid_code" -> stringResource(R.string.room_error_invalid_code)
                    "room_not_found" -> stringResource(R.string.room_error_not_found)
                    "host_closed" -> stringResource(R.string.room_host_closed)
                    else -> stringResource(R.string.room_error_connection)
                }
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                ) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }

            if (!uiState.isActive) {
                IdleRoomTabs(
                    selectedTab = idleTab,
                    socialBadge = socialState.totalBadgeCount,
                    onSelectTab = {
                        idleTab = it
                        ListenRoomManager.clearError()
                    },
                )
                Spacer(Modifier.height(14.dp))
                if (idleTab == 2) {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        SocialTabContent(
                            context = context,
                            socialState = socialState,
                            activeRoomCode = "",
                            onJoinInvitedRoom = { code ->
                                activeTab = 0
                                SocialManager.openConversation(null)
                                ListenRoomManager.joinRoom(code, usernameInput)
                            },
                        )
                    }
                } else {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        IdleRoomContent(
                            selectedTab = idleTab,
                            username = usernameInput,
                            currentHandle = uiState.localHandle,
                            onUsernameChange = { raw ->
                                usernameInput = raw.take(20)
                                ListenRoomManager.updateUsername(usernameInput)
                            },
                            joinCode = joinCode,
                            isSearching = uiState.isSearchingRoom,
                            onJoinCodeChange = { joinCode = it.uppercase().take(16) },
                            onCreate = {
                                activeTab = 0
                                ListenRoomManager.createRoom(usernameInput)
                            },
                            onJoin = {
                                activeTab = 0
                                ListenRoomManager.joinRoom(joinCode, usernameInput)
                            },
                        )
                    }
                }
            } else {
                // Active room 3-tab switcher: Room / Chat / Friends
                ActiveRoomTabs(
                    selectedTab = activeTab,
                    unreadChatCount = uiState.unreadChatCount,
                    socialBadge = socialState.totalBadgeCount,
                    onSelectTab = { activeTab = it },
                )
                Spacer(Modifier.height(14.dp))

                when (activeTab) {
                    0 -> Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        ActiveRoomOverview(
                            context = context,
                            uiState = uiState,
                            socialState = socialState,
                            onLeave = { ListenRoomManager.leaveRoom(sendNotice = true) },
                        )
                    }
                    1 -> ActiveRoomChatContent(
                        messages = uiState.chatMessages,
                        onSendMessage = { text -> ListenRoomManager.sendChatMessage(text, isReaction = false) },
                        onSendReaction = { emoji -> ListenRoomManager.sendChatMessage(emoji, isReaction = true) },
                    )
                    else -> Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        SocialTabContent(
                            context = context,
                            socialState = socialState,
                            activeRoomCode = uiState.roomCode,
                            onJoinInvitedRoom = { code ->
                                activeTab = 0
                                SocialManager.openConversation(null)
                                ListenRoomManager.joinRoom(code, usernameInput)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IdleRoomTabs(
    selectedTab: Int,
    socialBadge: Int,
    onSelectTab: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val friendsBase = stringResource(R.string.social_tab_friends)
        val friendsLabel = if (socialBadge > 0 && selectedTab != 2) "$friendsBase ($socialBadge)" else friendsBase
        listOf(
            stringResource(R.string.room_tab_create),
            stringResource(R.string.room_tab_join),
            friendsLabel,
        ).forEachIndexed { idx, label ->
            val selected = selectedTab == idx
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                    .clickable { onSelectTab(idx) }
                    .padding(vertical = 10.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ActiveRoomTabs(
    selectedTab: Int,
    unreadChatCount: Int,
    socialBadge: Int,
    onSelectTab: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val roomLabel = stringResource(R.string.room_tab_overview)
        val chatBase = stringResource(R.string.room_tab_chat)
        val chatLabel = if (unreadChatCount > 0 && selectedTab != 1) "$chatBase ($unreadChatCount)" else chatBase
        val friendsBase = stringResource(R.string.social_tab_friends)
        val friendsLabel = if (socialBadge > 0 && selectedTab != 2) "$friendsBase ($socialBadge)" else friendsBase

        listOf(roomLabel, chatLabel, friendsLabel).forEachIndexed { idx, label ->
            val selected = selectedTab == idx
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                    .clickable { onSelectTab(idx) }
                    .padding(vertical = 10.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun IdleRoomContent(
    selectedTab: Int,
    username: String,
    currentHandle: String,
    onUsernameChange: (String) -> Unit,
    joinCode: String,
    isSearching: Boolean,
    onJoinCodeChange: (String) -> Unit,
    onCreate: () -> Unit,
    onJoin: () -> Unit,
) {

    val previewHandle = remember(username, currentHandle) {
        val tag = currentHandle.substringAfter('#', "")
        val clean = RoomHandleCodec.sanitizeUsername(username).ifBlank { "upchord" }
        if (tag.isNotBlank()) "@$clean#$tag" else "@$clean"
    }

    OutlinedTextField(
        value = username,
        onValueChange = onUsernameChange,
        label = { Text(stringResource(R.string.room_username_label)) },
        supportingText = {
            Text(
                text = stringResource(R.string.room_handle_preview, previewHandle),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        },
        prefix = { Text("@") },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    )

    Spacer(Modifier.height(10.dp))

    if (selectedTab == 0) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(14.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.room_e2ee_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        Button(
            onClick = onCreate,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
        ) {
            Text(
                text = stringResource(R.string.room_create_action),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    } else {
        OutlinedTextField(
            value = joinCode,
            onValueChange = onJoinCodeChange,
            label = { Text(stringResource(R.string.room_code_input_label)) },
            placeholder = { Text("UC-XXXX-XXXX") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(16.dp))

        Button(
            onClick = onJoin,
            enabled = !isSearching && RoomCodeCodec.isValid(joinCode),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
        ) {
            if (isSearching) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.room_status_connecting),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            } else {
                Text(
                    text = stringResource(R.string.room_join_action),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun ActiveRoomOverview(
    context: Context,
    uiState: ListenRoomUiState,
    socialState: SocialUiState,
    onLeave: () -> Unit,
) {
    val statusText = when (uiState.connectionState) {
        RoomConnectionState.CONNECTED -> stringResource(R.string.room_status_connected)
        RoomConnectionState.CONNECTING -> stringResource(R.string.room_status_connecting)
        RoomConnectionState.RECONNECTING -> stringResource(R.string.room_status_reconnecting)
        else -> stringResource(R.string.room_status_disconnected)
    }
    val relayHost = uiState.activeRelay.removePrefix("wss://").substringBefore('/')

    // Status + Room Code Card
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (uiState.connectionState == RoomConnectionState.CONNECTED) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                            ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (relayHost.isNotBlank()) "$statusText · $relayHost" else statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "${uiState.memberCount}/$MAX_ROOM_MEMBERS",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Spacer(Modifier.height(12.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.room_code_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = uiState.roomCode,
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                }
                IconButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("UpChord Room", uiState.roomCode))
                        Toast.makeText(
                            context,
                            context.getString(R.string.room_code_copied),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.room_copy_code),
                    )
                }
                IconButton(
                    onClick = {
                        val shareText = context.getString(R.string.room_share_message, uiState.roomCode)
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, shareText)
                        }
                        context.startActivity(Intent.createChooser(sendIntent, null))
                    },
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = stringResource(R.string.room_share_code),
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // Currently synced track card
    uiState.currentTrack?.let { track ->
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(12.dp),
            ) {
                if (track.artworkUrl.isNotBlank()) {
                    AsyncImage(
                        model = track.artworkUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                } else {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (track.isPlaying) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    // Members roster with persistent @username#XXXX handles
    Text(
        text = stringResource(R.string.room_members_header, uiState.memberCount, MAX_ROOM_MEMBERS),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 6.dp)) {
            uiState.members.forEach { member ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = if (member.isHost) Icons.Rounded.Star else Icons.Rounded.Person,
                        contentDescription = null,
                        tint = if (member.isHost) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = member.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (member.isHost) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (member.handle.isNotBlank()) {
                            Text(
                                text = member.handle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (member.isHost) {
                        Text(
                            text = stringResource(R.string.room_role_host),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (member.pubkey.isNotBlank() && member.pubkey != socialState.myPubkey) {
                        val fStatus = socialState.friends.firstOrNull { it.pubkey == member.pubkey }?.status
                        IconButton(
                            onClick = {
                                if (fStatus == FriendStatus.ACCEPTED) {
                                    SocialManager.openConversation(member.pubkey)
                                } else {
                                    SocialManager.sendFollowRequest(member.pubkey, member.name, member.handle)
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.social_request_sent),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                imageVector = if (fStatus == FriendStatus.ACCEPTED) Icons.Rounded.Check else Icons.Rounded.PersonAdd,
                                contentDescription = stringResource(R.string.social_add_friend),
                                tint = if (fStatus == FriendStatus.ACCEPTED) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(18.dp))

    FilledTonalButton(
        onClick = onLeave,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp),
    ) {
        Text(
            text = if (uiState.role == RoomRole.HOST) {
                stringResource(R.string.room_close_action)
            } else {
                stringResource(R.string.room_leave_action)
            },
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ActiveRoomChatContent(
    messages: List<RoomChatMessage>,
    onSendMessage: (String) -> Unit,
    onSendReaction: (String) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val timeFormatter = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 220.dp, max = 320.dp),
    ) {
        if (messages.isEmpty()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
            ) {
                Text(
                    text = stringResource(R.string.room_chat_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(messages, key = { it.id }) { msg ->
                    ChatMessageRow(msg = msg, timeLabel = timeFormatter.format(Date(msg.sentAtMs)))
                }
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    // Quick reaction bar
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        QUICK_REACTIONS.forEach { emoji ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onSendReaction(emoji) },
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    Text(
                        text = emoji,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    // Message input row
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it.take(MAX_CHAT_MESSAGE_LENGTH) },
            placeholder = { Text(stringResource(R.string.room_chat_placeholder)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(
                onSend = {
                    if (draft.isNotBlank()) {
                        onSendMessage(draft)
                        draft = ""
                    }
                },
            ),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.weight(1f),
        )
        FilledIconButton(
            onClick = {
                if (draft.isNotBlank()) {
                    onSendMessage(draft)
                    draft = ""
                }
            },
            enabled = draft.isNotBlank(),
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Send,
                contentDescription = stringResource(R.string.room_chat_send),
            )
        }
    }
}

@Composable
private fun ChatMessageRow(
    msg: RoomChatMessage,
    timeLabel: String,
) {
    if (msg.isReaction) {
        Row(
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                shape = RoundedCornerShape(20.dp),
            ) {
                Text(
                    text = "${msg.senderName} ${msg.text}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                )
            }
        }
        return
    }

    Row(
        horizontalArrangement = if (msg.isSelf) Arrangement.End else Arrangement.Start,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Surface(
            color = if (msg.isSelf) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            shape = RoundedCornerShape(
                topStart = 16.dp,
                topEnd = 16.dp,
                bottomStart = if (msg.isSelf) 16.dp else 4.dp,
                bottomEnd = if (msg.isSelf) 4.dp else 16.dp,
            ),
            modifier = Modifier.widthIn(max = 260.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = msg.senderHandle.ifBlank { msg.senderName },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (msg.isSelf) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = msg.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (msg.isSelf) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
            }
        }
    }
}
