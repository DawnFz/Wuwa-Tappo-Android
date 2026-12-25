package cn.ogay.wta.feature.history

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import cn.ogay.wta.R
import cn.ogay.wta.app.AppContainer
import cn.ogay.wta.core.data.RoomHistory
import cn.ogay.wta.databinding.ItemRecentRoomBinding
import cn.ogay.wta.databinding.PageOnlineBinding
import cn.ogay.wta.feature.common.TappoConfirmDialog
import cn.ogay.wta.feature.common.observeVisiblePage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Optional local history on the idle page; selection is never a request to join. */
internal class RoomHistoryController(
    private val activity: AppCompatActivity,
    private val page: PageOnlineBinding,
    private val container: AppContainer,
    visible: Flow<Boolean>,
    private val notify: (String) -> Unit,
) {
    private val binding = page.roomHistory
    private val store = container.roomHistory
    private val profile = container.sessionManager.profile
    private val dialog = TappoConfirmDialog(activity)
    private val adapter = RecentRoomsAdapter(::fill, ::pin)
    private var lastFill: RecentRoom? = null
    private var account = 0L
    private var history = RoomHistory()

    init {
        binding.recentRooms.layoutManager = LinearLayoutManager(activity)
        binding.recentRooms.adapter = adapter
        binding.recordRooms.setOnClickListener {
            val enabled = binding.recordRooms.isChecked
            change(account) { store.enabled(it, enabled) }
        }
        binding.clearRooms.setOnClickListener { confirmClear(account) }
        activity.lifecycleScope.launch {
            profile.map { it?.id }.distinctUntilChanged().collect { id ->
                if (lastFill?.account != id) forgetFill()
            }
        }
        val idle = combine(visible, container.roomManager.state) { selected, state -> selected && !state.inRoom }
        activity.observeVisiblePage(idle) {
            profile.map { it?.id ?: 0L }.distinctUntilChanged().collectLatest { id ->
                if (id <= 0) return@collectLatest
                account = id
                try {
                    store.observe(id).collect { render(id, it) }
                } finally {
                    account = 0
                    dialog.dismiss()
                    binding.root.isVisible = false
                    adapter.submitList(null)
                    history = RoomHistory()
                }
            }
        }
    }

    /** Do not let recycled rows act on another account or while an actual join is pending. */
    private fun active(id: Long): Boolean {
        val state = container.roomManager.state.value
        return id > 0 && id == account && id == profile.value?.id && !state.inRoom && !state.loading
    }

    /** Bind the check mark without firing the click listener. */
    private fun render(id: Long, value: RoomHistory) {
        if (id != profile.value?.id || account != id) return
        history = value
        binding.root.isVisible = true
        binding.recordRooms.isChecked = value.enabled
        binding.clearRooms.isVisible = value.recent.isNotEmpty()
        adapter.submitList(value.numbers.map { RecentRoom(id, it, it in value.pinned) })
    }

    /** A typed or filled number still needs the ordinary join button. */
    private fun fill(row: RecentRoom) {
        if (!active(row.account) || row.number !in history.recent) return
        lastFill = row
        page.roomNoInput.setText(row.number)
        page.roomNoInput.setSelection(page.roomNoInput.length())
        page.roomNoInput.requestFocus()
    }

    /** Do not leave a recalled number on screen after clearing it or changing accounts. */
    private fun forgetFill() {
        val previous = lastFill ?: return
        lastFill = null
        if (page.roomNoInput.text.toString() == previous.number) page.roomNoInput.text?.clear()
    }

    /** The store repeats the limit check atomically in case two taps race. */
    private fun pin(row: RecentRoom) {
        if (!active(row.account)) return
        if (!row.pinned && history.pinsFull) {
            notify(activity.getString(R.string.history_limit))
            return
        }
        change(row.account) { store.pin(it, row.number, !row.pinned) }
    }

    /** Delete only the history for the account which opened this dialog. */
    private fun confirmClear(id: Long) {
        if (!active(id)) return
        dialog.show(
            title = activity.getString(R.string.history_clear_title),
            message = activity.getString(R.string.history_clear_note),
            confirmLabel = activity.getString(R.string.history_clear),
            danger = true,
        ) {
            change(id) { store.clear(it).also { cleared -> if (cleared) forgetFill() } }
        }
    }

    /** Revert a switch that could not be committed and report local failures without disk paths. */
    private fun change(id: Long, action: suspend (Long) -> Boolean) {
        if (!active(id)) {
            binding.recordRooms.isChecked = history.enabled
            return
        }
        activity.lifecycleScope.launch {
            if (!action(id) && active(id)) {
                binding.recordRooms.isChecked = history.enabled
                notify(activity.getString(R.string.history_failed))
            }
        }
    }
}

/** Identity includes the account even when the same room was visited by two people. */
private data class RecentRoom(val account: Long, val number: String, val pinned: Boolean)

/** A bounded, recyclable list inside the existing room viewport. */
private class RecentRoomsAdapter(
    private val fill: (RecentRoom) -> Unit,
    private val pin: (RecentRoom) -> Unit,
) : ListAdapter<RecentRoom, RecentRoomsAdapter.Holder>(object : DiffUtil.ItemCallback<RecentRoom>() {
    override fun areItemsTheSame(oldItem: RecentRoom, newItem: RecentRoom) =
        oldItem.account == newItem.account && oldItem.number == newItem.number
    override fun areContentsTheSame(oldItem: RecentRoom, newItem: RecentRoom) = oldItem == newItem
}) {
    /** Bind both actions to the displayed number, never the current sorted position. */
    class Holder(val binding: ItemRecentRoomBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemRecentRoomBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = with(holder.binding) {
        val row = getItem(position)
        recentNumber.text = row.number
        recentNumber.contentDescription = root.context.getString(R.string.history_fill, row.number)
        recentNumber.setOnClickListener { fill(row) }
        pinNumber.setText(if (row.pinned) R.string.history_unpin else R.string.history_pin)
        pinNumber.contentDescription = root.context.getString(R.string.history_pin_description, pinNumber.text, row.number)
        pinNumber.setOnClickListener { pin(row) }
    }
}
