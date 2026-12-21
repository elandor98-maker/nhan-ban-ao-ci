package com.onebitmonochrome.blacksbbox.view.apps

import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import cbfg.rvadapter.RVHolder
import cbfg.rvadapter.RVHolderFactory
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.bean.AppInfo
import com.onebitmonochrome.blacksbbox.databinding.ItemAppBinding
import android.util.Log
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.Color
import android.view.ViewTreeObserver
import androidx.recyclerview.widget.RecyclerView



class AppsAdapter : RVHolderFactory() {
    
    companion object {
        private const val TAG = "AppsAdapter"
        private const val MAX_ICON_SIZE = 96 
        private val DEFAULT_ICON_COLOR = Color.parseColor("#CCCCCC")
    }

    override fun createViewHolder(parent: ViewGroup?, viewType: Int, item: Any): RVHolder<out Any> {
        return try {
            AppsVH(inflate(R.layout.item_app, parent))
        } catch (e: Exception) {
            Log.e(TAG, "Error creating ViewHolder: ${e.message}")
            
            FallbackAppsVH(inflate(R.layout.item_app, parent))
        }
    }

    class AppsVH(itemView: View) : RVHolder<AppInfo>(itemView) {
        val binding = ItemAppBinding.bind(itemView)
        private var currentIcon: Drawable? = null
        private var isAttached = false

        init {
            try {
                
                binding.icon.scaleType = ImageView.ScaleType.CENTER_CROP
                
                
                itemView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (isAttached) {
                            itemView.viewTreeObserver.removeOnPreDrawListener(this)
                        }
                        return true
                    }
                })
            } catch (e: Exception) {
                Log.e(TAG, "Error initializing ViewHolder: ${e.message}")
            }
        }

        override fun setContent(item: AppInfo, isSelected: Boolean, payload: Any?) {
            try {

                setIconSafely(item.icon, item.packageName)

                // Nhan Ban Ao 1.4: instances whose notification switch is OFF
                // (fully stopped when unused) show a gently dimmed icon, so
                // a sleeping instance is recognisable at a glance.
                binding.icon.alpha = if (item.notificationsEnabled) 1f else 0.45f

                // 1.14 status dot (recorded evidence only, see
                // InstanceStore.sessionDot): green ONLY for a fresh
                // proven LIVE verdict, red ONLY for a fresh proven
                // DEAD/LOGIN verdict, grey "chưa kiểm tra" for
                // everything else. No yellow, no estimate from data
                // size or backup age — that 1.13 guess showed
                // permanently-locked accounts as green. In 1.14 no
                // activity is proven yet, so every dot is grey.
                // Built as a GradientDrawable instead of tinting the
                // XML shape: backgroundTintList dyed the white stroke
                // too, so the border disappeared into the fill.
                val dotColor = when (item.sessionStatus) {
                    2 -> Color.parseColor("#2ECC71")
                    1, 3 -> Color.parseColor("#E74C3C")
                    0 -> Color.parseColor("#9E9E9E")
                    else -> null
                }
                if (dotColor == null) {
                    binding.statusDot.visibility = View.GONE
                } else {
                    binding.statusDot.visibility = View.VISIBLE
                    binding.statusDot.backgroundTintList = null
                    binding.statusDot.background =
                            android.graphics.drawable.GradientDrawable().apply {
                                shape = android.graphics.drawable.GradientDrawable.OVAL
                                setColor(dotColor)
                                val strokePx = (1.5f *
                                        itemView.resources.displayMetrics.density)
                                        .toInt().coerceAtLeast(1)
                                setStroke(strokePx, Color.WHITE)
                            }
                    binding.statusDot.contentDescription = when (item.sessionStatus) {
                        2 -> "Đã kiểm tra: phiên đang sống" +
                                checkedAtSuffix(item.sessionVerdictAtMs)
                        1 -> "Đã kiểm tra: phiên đã chết" +
                                checkedAtSuffix(item.sessionVerdictAtMs)
                        3 -> "Đã kiểm tra: cần đăng nhập lại" +
                                checkedAtSuffix(item.sessionVerdictAtMs)
                        else -> buildString {
                            append("Chưa kiểm tra")
                            // A verdict exists but is too old to show
                            // as green/red (sessionDot already fell
                            // back to grey); say so instead of
                            // implying it was never checked. Age is
                            // re-checked here so a verdict timestamp
                            // in the future (clock moved backwards)
                            // is not misreported as "> 7 days old".
                            if (item.sessionVerdictAtMs > 0L &&
                                            System.currentTimeMillis() -
                                                            item.sessionVerdictAtMs >
                                                    7L * 24 * 60 * 60 * 1000
                            ) {
                                append(", lần kiểm tra trước đã quá 7 ngày")
                            }
                            if (item.sessionLastResumedAtMs > 0L) {
                                append(", mở gần nhất ")
                                append(formatDotTime(item.sessionLastResumedAtMs))
                            } else {
                                append(", chưa ghi nhận lần mở nào")
                            }
                        }
                    }
                }

                binding.name.text = item.name ?: "Unknown App"
                
                
                if (item.isXpModule) {
                    binding.cornerLabel.visibility = View.VISIBLE
                } else {
                    binding.cornerLabel.visibility = View.INVISIBLE
                }
                
                
                isAttached = true
                
            } catch (e: Exception) {
                Log.e(TAG, "Error setting content for ${item.packageName}: ${e.message}")
                setSafeDefaults()
            }
        }

        // 1.14: ", kiểm tra lúc dd/MM HH:mm" for a proven verdict,
        // empty when no verdict time was recorded.
        private fun checkedAtSuffix(verdictAtMs: Long): String {
            return if (verdictAtMs > 0L) {
                ", kiểm tra lúc ${formatDotTime(verdictAtMs)}"
            } else {
                ""
            }
        }

        private fun formatDotTime(epochMs: Long): String {
            return try {
                java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault())
                        .format(java.util.Date(epochMs))
            } catch (e: Exception) {
                ""
            }
        }

        private fun setIconSafely(icon: Drawable?, packageName: String) {
            try {
                if (icon != null) {
                    
                    val optimizedIcon = optimizeIcon(icon)
                    binding.icon.setImageDrawable(optimizedIcon)
                    currentIcon = optimizedIcon
                } else {
                    
                    binding.icon.setImageDrawable(createDefaultIcon())
                    currentIcon = null
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set icon for $packageName: ${e.message}")
                binding.icon.setImageDrawable(createDefaultIcon())
                currentIcon = null
            }
        }

        private fun optimizeIcon(icon: Drawable): Drawable {
            return try {
                
                if (icon is BitmapDrawable) {
                    val bitmap = icon.bitmap
                    if (bitmap.width > MAX_ICON_SIZE || bitmap.height > MAX_ICON_SIZE) {
                        
                        val scaledBitmap = Bitmap.createScaledBitmap(
                            bitmap, MAX_ICON_SIZE, MAX_ICON_SIZE, true
                        )
                        BitmapDrawable(itemView.resources, scaledBitmap)
                    } else {
                        icon
                    }
                } else {
                    icon
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error optimizing icon: ${e.message}")
                icon
            }
        }

        private fun createDefaultIcon(): Drawable {
            return try {
                ColorDrawable(DEFAULT_ICON_COLOR)
            } catch (e: Exception) {
                Log.w(TAG, "Error creating default icon: ${e.message}")
                ColorDrawable(Color.GRAY)
            }
        }

        private fun setSafeDefaults() {
            try {
                binding.icon.setImageDrawable(createDefaultIcon())
                binding.name.text = "Unknown App"
                binding.cornerLabel.visibility = View.INVISIBLE
                binding.statusDot.visibility = View.GONE
            } catch (e: Exception) {
                Log.e(TAG, "Error setting safe defaults: ${e.message}")
            }
        }
    }

    
    class FallbackAppsVH(itemView: View) : RVHolder<AppInfo>(itemView) {
        val binding = ItemAppBinding.bind(itemView)

        override fun setContent(item: AppInfo, isSelected: Boolean, payload: Any?) {
            try {

                binding.icon.setImageDrawable(ColorDrawable(DEFAULT_ICON_COLOR))
                binding.icon.alpha = if (item.notificationsEnabled) 1f else 0.45f
                binding.name.text = item.name ?: "Unknown App"
                binding.cornerLabel.visibility = View.INVISIBLE
                binding.statusDot.visibility = View.GONE
            } catch (e: Exception) {
                Log.e(TAG, "Error in fallback ViewHolder: ${e.message}")
            }
        }
    }
}