package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.DiscoverUser
import com.airhybrid.app.core.StaffRole

/**
 * Instagram-style "Suggested / All Users" directory adapter inside Requests tab (DiffUtil-powered).
 * Shows @username, Display Name, Blue Verified badge (Admin/Owner), Bio — NEVER exposes email or phone.
 */
class DiscoverUserAdapter(
    private val isAlreadyFriend: (DiscoverUser) -> Boolean,
    private val isFollowing: (DiscoverUser) -> Boolean,
    private val isFollowingUs: (DiscoverUser) -> Boolean,
    private val staffRoleForUser: (DiscoverUser) -> StaffRole = { StaffRole.USER },
    private val onFollowClick: (DiscoverUser) -> Unit
) : RecyclerView.Adapter<DiscoverUserAdapter.VH>() {

    data class DiscRow(
        val user: DiscoverUser,
        val friends: Boolean,
        val following: Boolean,
        val follower: Boolean,
        val staffRole: StaffRole
    )

    private val items = mutableListOf<DiscRow>()

    fun submitList(list: List<DiscoverUser>) {
        val next = list.map { u ->
            DiscRow(
                user = u,
                friends = isAlreadyFriend(u),
                following = isFollowing(u),
                follower = isFollowingUs(u),
                staffRole = staffRoleForUser(u)
            )
        }
        val old = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].user.username.equals(next[newPos].user.username, ignoreCase = true)
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == next[newPos]
        })
        items.clear()
        items.addAll(next)
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_discover_user, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvDiscAvatar)
        private val tvName: TextView = itemView.findViewById(R.id.tvDiscName)
        private val tvMeta: TextView = itemView.findViewById(R.id.tvDiscMeta)
        private val btnFollow: TextView = itemView.findViewById(R.id.btnDiscFollow)

        fun bind(row: DiscRow) {
            val u = row.user
            val title = u.displayTitle()
            tvAvatar.text = title.firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            VerifiedBadgeHelper.bindNameWithBadge(tvName, title, row.staffRole)
            val bioPart = u.bio.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
            tvMeta.text = "@${u.username}$bioPart"

            when {
                row.friends -> {
                    btnFollow.text = "Friends"
                    btnFollow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1F2C34"))
                    btnFollow.setTextColor(Color.parseColor("#25D366"))
                }
                row.following -> {
                    btnFollow.text = "Following"
                    btnFollow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2A3942"))
                    btnFollow.setTextColor(Color.WHITE)
                }
                row.follower -> {
                    btnFollow.text = "Follow Back"
                    btnFollow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                    btnFollow.setTextColor(Color.parseColor("#0B141A"))
                }
                else -> {
                    btnFollow.text = "Follow"
                    btnFollow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                    btnFollow.setTextColor(Color.parseColor("#0B141A"))
                }
            }
            btnFollow.setOnClickListener { onFollowClick(u) }
            itemView.setOnClickListener { onFollowClick(u) }
        }
    }
}
