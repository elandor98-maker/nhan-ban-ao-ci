package com.onebitmonochrome.blackboxgallery

import android.graphics.Bitmap
import android.os.Build
import android.util.Size
import java.util.concurrent.Executors
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.onebitmonochrome.blackboxgallery.databinding.ItemMediaBinding

private val THUMB_EXECUTOR = Executors.newFixedThreadPool(3)

class GalleryMediaAdapter(
    private val onClicked: (GalleryMediaItem) -> Unit
) : RecyclerView.Adapter<GalleryMediaAdapter.MediaViewHolder>() {

    private val items = mutableListOf<GalleryMediaItem>()

    fun submit(newItems: List<GalleryMediaItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MediaViewHolder {
        return MediaViewHolder(
            ItemMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )
    }

    override fun onBindViewHolder(holder: MediaViewHolder, position: Int) {
        holder.bind(items[position], onClicked)
    }

    override fun getItemCount(): Int = items.size

    class MediaViewHolder(
        private val binding: ItemMediaBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: GalleryMediaItem, onClicked: (GalleryMediaItem) -> Unit) {
            binding.fileNameView.text = item.displayName
            binding.videoBadge.visibility = if (item.isVideo) android.view.View.VISIBLE else android.view.View.GONE
            binding.thumbnailView.setImageResource(R.drawable.ic_video_placeholder)
            if (!item.isVideo) {
                // 1.23: never readBytes/decode on the main thread
                // (large photos froze the picker = dead button).
                val tag = item.uri.toString()
                binding.thumbnailView.tag = tag
                THUMB_EXECUTOR.execute {
                    val bmp = loadBitmap(item)
                    binding.thumbnailView.post {
                        if (binding.thumbnailView.tag == tag && bmp != null) {
                            binding.thumbnailView.setImageBitmap(bmp)
                        }
                    }
                }
            }
            binding.root.setOnClickListener { onClicked(item) }
        }

        private fun loadBitmap(item: GalleryMediaItem): Bitmap? {
            return try {
                val resolver = binding.root.context.contentResolver
                if (Build.VERSION.SDK_INT >= 29) {
                    resolver.loadThumbnail(item.uri, Size(320, 320), null)
                } else {
                    resolver.openInputStream(item.uri)?.use {
                        android.graphics.BitmapFactory.decodeStream(it)
                    }
                }
            } catch (t: Throwable) {
                null
            }
        }
    }
}
