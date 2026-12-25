package cn.ogay.wta.feature.room

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import cn.ogay.wta.R
import cn.ogay.wta.core.data.CatalogRepository
import cn.ogay.wta.core.data.RoomManager
import cn.ogay.wta.core.data.RoomMemberAction
import cn.ogay.wta.core.data.RoomOverlayConfig
import cn.ogay.wta.core.data.RoomOverlayStore
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMemberTarget
import cn.ogay.wta.core.model.RoomOwnerSession
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.databinding.PageOnlineBinding
import cn.ogay.wta.feature.common.TappoConfirmDialog
import cn.ogay.wta.feature.common.observeVisiblePage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Room create/join/leave, public-state controls, member pet visibility and the
 * live member list. All network and socket work stays in the process-scoped
 * RoomManager.
 */
class RoomPageController(
    private val activity: AppCompatActivity,
    private val binding: PageOnlineBinding,
    private val roomManager: RoomManager,
    private val catalogRepository: CatalogRepository,
    private val roomOverlayStore: RoomOverlayStore,
    visible: Flow<Boolean>,
    private val onNotice: (String) -> Unit,
) {
    private val adapter = RoomMemberAdapter(::toggleMemberPet, ::confirmManagement)
    private val confirmation = TappoConfirmDialog(activity)
    private var pendingTarget: RoomMemberTarget? = null
    private var renderedOwner: RoomOwnerSession? = null
    private var renderedRoom: String? = null
    private var overlayConfig = RoomOverlayConfig()

    init {
        binding.roomMemberList.layoutManager = LinearLayoutManager(activity)
        binding.roomMemberList.adapter = adapter
        binding.roomCreateButton.setOnClickListener { roomManager.createRoom() }
        binding.roomJoinButton.setOnClickListener { joinFromInput() }
        binding.roomRandomJoinButton.setOnClickListener { roomManager.randomJoin() }
        binding.roomLeaveButton.setOnClickListener {
            // Never leave a new room using controls still labelled with the previous room number.
            if (renderedRoom != null && renderedRoom == roomManager.state.value.roomNo) roomManager.leaveRoom()
        }
        binding.roomCopyButton.setOnClickListener { copyRoomNumber() }
        binding.roomReconnectButton.setOnClickListener {
            if (roomManager.state.value.canRetrySync) roomManager.retryRoomSync() else roomManager.reconnect()
        }
        binding.roomOverlayPermissionButton.setOnClickListener { openOverlaySettings() }
        binding.roomNoInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                joinFromInput()
                true
            } else {
                false
            }
        }
        // Only a user click may write. Rebinding and saved view state are not consent to change a room.
        binding.roomPublicSwitch.setOnClickListener {
            roomManager.setPublic(binding.roomPublicSwitch.isChecked, renderedOwner)
        }
        binding.roomOnlyShowSelfSwitch.setOnClickListener {
            val checked = binding.roomOnlyShowSelfSwitch.isChecked
            activity.lifecycleScope.launch { roomOverlayStore.setOnlyShowSelf(checked) }
        }
        observe(visible)
    }

    /** System permission may change without a room update or lifecycle stop. */
    fun onResume() {
        if (binding.root.isVisible && roomManager.state.value.inRoom) renderOverlayPermission()
    }

    /** Refresh the permission hint without rebuilding the member list. */
    private fun renderOverlayPermission() {
        val granted = Settings.canDrawOverlays(activity)
        binding.roomOverlayHintText.isVisible = !granted
        binding.roomOverlayPermissionButton.isVisible = !granted
    }

    private fun joinFromInput() {
        val roomNo = binding.roomNoInput.text?.toString().orEmpty()
        binding.roomNoInput.clearFocus()
        roomManager.joinRoom(roomNo)
    }

    /** Copy only the raw current identifier, leaving the manual join field and selection untouched. */
    private fun copyRoomNumber() {
        val number = roomManager.state.value.roomNo?.trim().orEmpty()
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val copied = try {
            if (number.isEmpty() || clipboard == null) false else {
                clipboard.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.room_no_hint), number))
                true
            }
        } catch (_: RuntimeException) {
            false
        }
        onNotice(activity.getString(if (copied) R.string.room_copied else R.string.room_copy_failed))
    }

    /** A recycled row or an old confirmation must never target a different room or a reused uid. */
    private fun canConfirm(target: RoomMemberTarget): Boolean {
        val state = roomManager.state.value
        return binding.root.isShown && !state.loading && state.managementTarget(target.uid) == target
    }

    /** Show the target id as well as the name, since two members can have the same nickname. */
    private fun confirmManagement(action: RoomMemberAction, target: RoomMemberTarget) {
        if (!canConfirm(target)) return
        val label = activity.getString(action.label)
        val name = target.nickname.ifBlank { activity.getString(R.string.room_member_fallback, target.uid) }
        val message = when (action) {
            RoomMemberAction.Kick -> R.string.room_kick_confirmation
            RoomMemberAction.Transfer -> R.string.room_transfer_confirmation
        }
        pendingTarget = target
        confirmation.show(
            title = label,
            message = activity.getString(message, name, target.uid, target.room.roomNo),
            confirmLabel = label,
            danger = true,
            onCancel = { pendingTarget = null },
            onConfirm = {
                val valid = pendingTarget === target && canConfirm(target)
                pendingTarget = null
                if (valid) roomManager.manageMember(action, target)
            },
        )
    }

    /** Lifecycle stop and invalidated membership both cancel a dialog without submitting it. */
    private fun dismissConfirmation() {
        pendingTarget = null
        confirmation.dismiss()
    }

    /** Confirmations and view subscriptions end with this tab, not the process-wide room connection. */
    private fun observe(visible: Flow<Boolean>) {
        activity.observeVisiblePage(visible) {
            try {
                combine(roomManager.state, catalogRepository.index, roomOverlayStore.config, ::RoomPanel)
                    .collect(::render)
            } finally {
                renderedRoom = null
                renderedOwner = null
                dismissConfirmation()
            }
        }
    }

    /** Render the roster, names and visibility switches from one combined snapshot. */
    private data class RoomPanel(val state: RoomUiState, val index: CatalogIndex?, val config: RoomOverlayConfig)

    private fun render(panel: RoomPanel) {
        val state = panel.state
        overlayConfig = panel.config
        if (pendingTarget?.let { !canConfirm(it) } == true) dismissConfirmation()
        renderedRoom = state.roomNo
        renderedOwner = state.ownerSession
        val inRoom = state.roomNo != null
        binding.roomIdleCard.isVisible = !inRoom
        binding.roomActiveCard.isVisible = inRoom
        binding.roomMembersTitle.isVisible = inRoom
        binding.roomMemberList.isVisible = inRoom
        binding.roomLoadingIndicator.isVisible = state.loading

        binding.roomCreateButton.isEnabled = !state.loading
        binding.roomJoinButton.isEnabled = !state.loading
        binding.roomRandomJoinButton.isEnabled = !state.loading
        binding.roomNoInput.isEnabled = !state.loading

        if (inRoom) {
            renderActiveRoom(state)
            adapter.submitList(memberRows(state, panel.index))
        } else {
            binding.roomPublicSwitch.isEnabled = false
            binding.roomOnlyShowSelfSwitch.isEnabled = false
            binding.roomOverlayHintText.isVisible = false
            binding.roomOverlayPermissionButton.isVisible = false
            adapter.submitList(emptyList())
        }

        binding.roomNoticeText.isVisible = !state.notice.isNullOrBlank()
        binding.roomNoticeText.text = state.notice.orEmpty()
        val error = state.error ?: state.sync.error
        binding.roomErrorText.isVisible = error != null
        binding.roomErrorText.text = error?.displayText().orEmpty()
    }

    /** The PC count includes offline members; its display maximum is not a server-side limit. */
    private fun renderActiveRoom(state: RoomUiState) = with(binding) {
        roomNumberText.text = activity.getString(R.string.room_number, state.roomNo.orEmpty())
        roomConnectionText.setText(connectionLabel(state))
        roomLeaveButton.isEnabled = !state.loading
        val retrySync = state.canRetrySync
        roomReconnectButton.isVisible = state.connection == RoomConnectionState.Disconnected || retrySync
        roomReconnectButton.setText(if (retrySync) R.string.room_sync_retry else R.string.room_reconnect)
        roomReconnectButton.isEnabled = !state.loading
        renderOverlayPermission()
        roomMembersTitle.text = if (state.sync.roster == RoomSyncPhase.Ready) {
            val count = activity.getString(R.string.room_members_title, state.members.size)
            activity.getString(R.string.room_members_reference, count, PC_REFERENCE_CAPACITY)
        } else {
            activity.getString(R.string.room_members_unknown)
        }
        renderSwitches(state)
    }

    /** Never display an unavailable `p` flag as a private room, even during a reconnect. */
    private fun renderSwitches(state: RoomUiState) = with(binding) {
        roomPublicStatusText.isVisible = state.sync.roster == RoomSyncPhase.Ready
        roomPublicStatusText.setText(when (state.isPublic) {
            true -> R.string.room_status_public
            false -> R.string.room_status_private
            null -> R.string.room_public_unknown
        })
        roomPublicControls.isVisible = renderedOwner != null
        roomPublicNote.isVisible = renderedOwner != null
        roomPublicSwitch.isChecked = state.isPublic == true
        roomOnlyShowSelfSwitch.isChecked = overlayConfig.onlyShowSelf
        roomPublicSwitch.isEnabled = !state.loading && renderedOwner != null
        roomOnlyShowSelfSwitch.isEnabled = true
    }

    /** A connected transport can still be missing one or both room snapshots. */
    private fun connectionLabel(state: RoomUiState): Int = when (state.connection) {
        RoomConnectionState.Connecting -> R.string.room_connection_connecting
        RoomConnectionState.Connected -> when {
            state.sync.roster == RoomSyncPhase.Failed && state.sync.desktop == RoomSyncPhase.Failed ->
                R.string.room_sync_failed
            state.sync.roster == RoomSyncPhase.Failed -> R.string.room_sync_roster_failed
            state.sync.desktop == RoomSyncPhase.Failed || state.missingDesktop -> R.string.room_sync_desktop_failed
            state.sync.roster == RoomSyncPhase.Pending || state.sync.desktop == RoomSyncPhase.Pending ->
                R.string.room_syncing
            else -> R.string.room_connection_connected
        }
        RoomConnectionState.Reconnecting -> R.string.room_connection_reconnecting
        RoomConnectionState.Disconnected -> R.string.room_connection_disconnected
    }

    private fun memberRows(state: RoomUiState, index: CatalogIndex?): List<RoomMemberRow> {
        return state.members.map { member ->
            val roleName = index?.character(member.roleId)?.displayName
            val accessoryName = index?.accessory(member.accessoryId)?.displayName
            val badge = buildList {
                if (member.isOwner) add(activity.getString(R.string.room_member_owner))
                if (member.uid == state.selfUid) add(activity.getString(R.string.room_member_self))
                if (!member.online) add(activity.getString(R.string.room_member_offline_badge))
            }.joinToString(" · ")
            val meta = buildList {
                add(
                    roleName?.let { activity.getString(R.string.room_member_role, it) }
                        ?: activity.getString(R.string.room_member_role_unknown),
                )
                accessoryName?.let { add(activity.getString(R.string.room_member_accessory, it)) }
                add(activity.getString(R.string.room_member_uid, member.uid))
                add(
                    activity.getString(
                        if (member.online) R.string.room_member_online else R.string.room_member_offline_state,
                    ),
                )
            }.joinToString(" · ")
            RoomMemberRow(
                uid = member.uid,
                name = member.nickname.ifBlank {
                    activity.getString(R.string.room_member_fallback, member.uid)
                },
                badge = badge,
                meta = meta,
                canTogglePet = member.uid != state.selfUid && member.online,
                petVisible = overlayConfig.isMemberPetVisible(member.uid, state.selfUid),
                toggleEnabled = !overlayConfig.onlyShowSelf,
                target = renderedOwner?.targetFor(member),
                managementEnabled = !state.loading,
            )
        }
    }

    private fun toggleMemberPet(uid: Int) {
        val state = roomManager.state.value
        val member = state.members.firstOrNull { it.uid == uid } ?: return
        if (member.uid == state.selfUid || !member.online) return
        val visible = overlayConfig.isMemberPetVisible(uid, state.selfUid)
        activity.lifecycleScope.launch {
            roomOverlayStore.setMemberVisible(uid, !visible)
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "package:${activity.packageName}".toUri(),
        )
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            onNotice(activity.getString(R.string.room_overlay_permission_unavailable))
        }
    }

    private companion object {
        const val PC_REFERENCE_CAPACITY = 20
    }
}
