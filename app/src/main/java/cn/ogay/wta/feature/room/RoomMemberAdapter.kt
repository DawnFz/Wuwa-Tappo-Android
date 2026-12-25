package cn.ogay.wta.feature.room

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Button
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import cn.ogay.wta.R
import cn.ogay.wta.core.data.RoomMemberAction
import cn.ogay.wta.core.model.RoomMemberTarget
import cn.ogay.wta.databinding.ItemRoomMemberBinding

/** Row buttons and their confirmation share one action label. */
internal val RoomMemberAction.label: Int
    get() = when (this) {
        RoomMemberAction.Kick -> R.string.room_kick_member
        RoomMemberAction.Transfer -> R.string.room_transfer_owner
    }

data class RoomMemberRow(
    val uid: Int,
    val name: String,
    val badge: String,
    val meta: String,
    val canTogglePet: Boolean = false,
    val petVisible: Boolean = true,
    val toggleEnabled: Boolean = true,
    val target: RoomMemberTarget? = null,
    val managementEnabled: Boolean = true,
)

/** Reused member rows for the room page; keyed by the server's user id. */
class RoomMemberAdapter(
    private val onTogglePet: (Int) -> Unit = {},
    private val onManage: (RoomMemberAction, RoomMemberTarget) -> Unit,
) : ListAdapter<RoomMemberRow, RoomMemberAdapter.Holder>(DIFF) {
    class Holder(val binding: ItemRoomMemberBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemRoomMemberBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        holder.binding.roomMemberName.text = row.name
        holder.binding.roomMemberBadge.text = row.badge
        holder.binding.roomMemberBadge.isVisible = row.badge.isNotBlank()
        holder.binding.roomMemberMeta.text = row.meta
        holder.binding.roomMemberActions.isVisible = row.target != null
        holder.binding.roomKickButton.bindAction(RoomMemberAction.Kick, row)
        holder.binding.roomTransferButton.bindAction(RoomMemberAction.Transfer, row)
        holder.binding.roomMemberVisibleButton.apply {
            isVisible = row.canTogglePet
            isEnabled = row.toggleEnabled
            alpha = if (row.toggleEnabled) 1f else 0.45f
            setImageResource(if (row.petVisible) R.drawable.ic_room_visible else R.drawable.ic_room_hidden)
            contentDescription = context.getString(
                if (row.petVisible) R.string.room_member_hide_pet else R.string.room_member_show_pet,
                row.name,
            )
            setOnClickListener { onTogglePet(row.uid) }
        }
    }

    /** Bind or clear both the listener and its enabled state when a holder changes role. */
    private fun Button.bindAction(action: RoomMemberAction, row: RoomMemberRow) {
        val target = row.target
        isEnabled = target != null && row.managementEnabled
        setText(action.label)
        contentDescription = context.getString(R.string.room_member_action_description, text, row.name)
        if (target == null) setOnClickListener(null) else setOnClickListener { onManage(action, target) }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<RoomMemberRow>() {
            override fun areItemsTheSame(oldItem: RoomMemberRow, newItem: RoomMemberRow): Boolean =
                oldItem.uid == newItem.uid

            override fun areContentsTheSame(oldItem: RoomMemberRow, newItem: RoomMemberRow): Boolean =
                oldItem == newItem
        }
    }
}
