package com.example.audiospatializer.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.audiospatializer.R
import com.example.audiospatializer.data.ConvertedTrack
import com.example.audiospatializer.util.FormatUtils
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.imageview.ShapeableImageView
import java.util.Locale

class MusicListAdapter(
    private val onPlay: (ConvertedTrack) -> Unit,
    private val onMore: (ConvertedTrack, View) -> Unit
) : RecyclerView.Adapter<MusicListAdapter.VH>() {

    private val items = mutableListOf<ConvertedTrack>()
    private var playingTrackId: Long? = null

    fun submit(list: List<ConvertedTrack>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun setPlayingTrackId(trackId: Long?) {
        if (playingTrackId == trackId) return
        playingTrackId = trackId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_music, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val track = items[position]
        val isPlaying = track.id == playingTrackId

        holder.title.text = track.displayName

        val duration = FormatUtils.formatDuration(track.durationMs)
        val rateStr = if (track.sampleRate % 1000 == 0) {
            "${track.sampleRate / 1000}kHz"
        } else {
            String.format(Locale.US, "%.1fkHz", track.sampleRate / 1000f)
        }
        val chStr = when (track.channelCount) {
            8 -> "7.1ch"
            6 -> "5.1ch"
            else -> "${track.channelCount}ch"
        }
        val profileStr = formatModeLabel(track.outputMode)
        val sizeStr = FormatUtils.formatFileSize(track.fileSizeBytes)

        holder.subtitle.text = "$duration · $rateStr · $chStr · $profileStr · $sizeStr"

        // Material 3 Expressive 再生中ハイライト（Dynamic Color & Dark Mode対応）
        val cardBg = MaterialColors.getColor(
            holder.card,
            if (isPlaying) com.google.android.material.R.attr.colorSecondaryContainer
            else com.google.android.material.R.attr.colorSurfaceContainerLow
        )
        val iconBg = MaterialColors.getColor(
            holder.musicIcon,
            if (isPlaying) androidx.appcompat.R.attr.colorPrimary
            else com.google.android.material.R.attr.colorSecondaryContainer
        )
        val iconTint = MaterialColors.getColor(
            holder.musicIcon,
            if (isPlaying) com.google.android.material.R.attr.colorOnPrimary
            else com.google.android.material.R.attr.colorOnSecondaryContainer
        )
        val titleColor = MaterialColors.getColor(
            holder.title,
            if (isPlaying) com.google.android.material.R.attr.colorOnSecondaryContainer
            else com.google.android.material.R.attr.colorOnSurface
        )

        holder.card.setCardBackgroundColor(cardBg)
        holder.musicIcon.setBackgroundColor(iconBg)
        holder.musicIcon.imageTintList = ColorStateList.valueOf(iconTint)
        holder.musicIcon.setImageResource(
            if (isPlaying) R.drawable.ic_spatial_audio_24 else R.drawable.ic_music_note_24
        )
        holder.title.setTextColor(titleColor)

        ExpressiveMotion.attachPressSpring(holder.card, 0.975f)
        holder.card.setOnClickListener { onPlay(track) }
        holder.more.setOnClickListener { onMore(track, it) }
    }

    private fun formatModeLabel(mode: String): String = when {
        mode.contains("BINAURAL_ENHANCED", ignoreCase = true) -> "バイノーラル強化"
        mode.contains("CINEMA", ignoreCase = true) -> "シネマ"
        mode.contains("STUDIO", ignoreCase = true) -> "スタジオ"
        mode.contains("IMMERSIVE", ignoreCase = true) -> "イマーシブ"
        mode.contains("7_1", ignoreCase = true) -> "7.1ch"
        mode.contains("FAST", ignoreCase = true) -> "高速"
        mode.contains("BINAURAL", ignoreCase = true) -> "バイノーラル"
        else -> "空間"
    }

    override fun getItemCount(): Int = items.size

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val card: MaterialCardView = v.findViewById(R.id.trackCard)
        val musicIcon: ShapeableImageView = v.findViewById(R.id.musicIcon)
        val title: TextView = v.findViewById(R.id.title)
        val subtitle: TextView = v.findViewById(R.id.subtitle)
        val more: MaterialButton = v.findViewById(R.id.moreBtn)
    }
}
