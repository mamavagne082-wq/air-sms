package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.DiscoverUser

/**
 * Instagram-style "Suggested / All Users" directory adapter inside Requests tab.
 * Shows @username, Display Name, Avatar, Bio — strictly NEVER exposes email or phone number.
 */
class DiscoverUserAdapter(
    private val isAlreadyFriend: (DiscoverUser) -> Boolean,
    private val isFollowing: (DiscoverUser) -> Boolean,
    private val isFollowingUs: (DiscoverUser) -> Boolean,
    private val onFollowClick: (DiscoverUser) -> Unit
) : RecyclerView.Adapter<DiscoverUserAdapter.VH>() {

    private val items = mutableListOf<DiscoverUser>()

    fun submitList(list: List<DiscoverUser>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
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

        fun bind(u: DiscoverUser) {
            val title = u.displayTitle()
            tvAvatar.text = title.firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            tvName.text = title
            val bioPart = u.bio.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
            tvMeta.text = "@${u.username}$bioPart"

            val friends = isAlreadyFriend(u)
            val following = isFollowing(u)
            val follower = isFollowingUs(u)

            when {
                friends -> {
                    btnFollow.text = "Friends"
                    btnFollow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1F2C34"))
                    btnFollow.setTextColor(Color.parseColor("#25D366"))
                }
                following -> {
                    btnFollow.text = "Following"
                    btnFollow.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2A3942"))
                    btnFollow.setTextColor(Color.WHITE)
                }
                follower -> {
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
