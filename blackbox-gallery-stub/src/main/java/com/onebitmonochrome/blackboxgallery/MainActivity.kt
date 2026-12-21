package com.onebitmonochrome.blackboxgallery

import android.app.Activity
import android.content.ClipData
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.onebitmonochrome.blackboxgallery.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    // Nhan Ban Ao 1.15: picker mode. When a guest app launches us with
    // GET_CONTENT / OPEN_DOCUMENT / PICK (e.g. Facebook Lite's selfie
    // upload), tapping an item must RETURN it to the caller instead of
    // opening the preview — before 1.15 the stub had no picker intent
    // filters at all, so the guest found no handler and its upload
    // button silently did nothing.
    private val pickerMode: Boolean
        get() = intent?.action in PICKER_ACTIONS

    private val adapter = GalleryMediaAdapter { item ->
        if (pickerMode) {
            returnPicked(item)
        } else {
            previewLauncher.launch(PreviewActivity.intentFor(this, item))
        }
    }

    private fun returnPicked(item: GalleryMediaItem) {
        // 1.23: camera contracts wait for a FILE at EXTRA_OUTPUT
        // (TakePicture) or a thumbnail Bitmap in "data"
        // (TakePicturePreview). Returning only a Uri read as a dead
        // button. Copy the picked bytes / thumbnail before RESULT_OK;
        // a failed copy is RESULT_CANCELED, never a fake OK.
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { fillCameraContract(item) }
            if (!ok) {
                setResult(Activity.RESULT_CANCELED)
                finish()
                return@launch
            }
            val result = Intent().apply {
                data = item.uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                clipData = ClipData.newRawUri(item.displayName, item.uri)
                thumbnailFor(item)?.let { putExtra("data", it) }
            }
            setResult(Activity.RESULT_OK, result)
            finish()
        }
    }

    private fun fillCameraContract(item: GalleryMediaItem): Boolean {
        val output: Uri? = try {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
        } catch (t: Throwable) {
            null
        }
        if (output == null) return true
        return try {
            val input = contentResolver.openInputStream(item.uri) ?: return false
            val out = contentResolver.openOutputStream(output, "wt") ?: return false
            input.use { i -> out.use { o -> i.copyTo(o) } }
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun thumbnailFor(item: GalleryMediaItem): Bitmap? {
        if (item.isVideo) return null
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                contentResolver.loadThumbnail(item.uri, Size(320, 320), null)
            } else {
                contentResolver.openInputStream(item.uri)?.use {
                    BitmapFactory.decodeStream(it)
                }
            }
        } catch (t: Throwable) {
            null
        }
    }

    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        supportActionBar?.title =
            if (pickerMode) "Chọn ảnh" else getString(R.string.app_name)
        loadMedia()
    }

    /** Requested mime families from the caller, e.g. ["image"]. */
    private fun requestedFamilies(): Set<String> {
        val types = mutableListOf<String>()
        intent?.type?.let { types += it }
        intent?.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.let { types += it }
        val families = types.mapNotNull { it.substringBefore('/').takeIf { f -> f != "*" } }
            .toSet()
        return families
    }
    private val previewLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            loadMedia()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.title =
            if (pickerMode) "Chọn ảnh" else getString(R.string.app_name)
        binding.recyclerView.layoutManager = GridLayoutManager(this, 2)
        binding.recyclerView.adapter = adapter
        binding.refreshButton.setOnClickListener { loadMedia() }
        loadMedia()
    }

    override fun onResume() {
        super.onResume()
        loadMedia()
    }

    private fun loadMedia() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                try { queryMedia() } catch (t: Throwable) { emptyList() }
            }
            adapter.submit(items)
            binding.emptyView.visibility =
                if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        }
    }

    private fun queryMedia(): List<GalleryMediaItem> {
        val items = mutableListOf<GalleryMediaItem>()
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        // Picker callers asking only for images (selfie upload) must
        // not be shown videos, and vice versa.
        val families = if (pickerMode) requestedFamilies() else emptySet()
        val wantImages = families.isEmpty() || "image" in families
        val wantVideos = families.isEmpty() || "video" in families
        val wantedTypes = mutableListOf<String>()
        if (wantImages) wantedTypes += MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString()
        if (wantVideos) wantedTypes += MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
        if (wantedTypes.isEmpty()) {
            wantedTypes += MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString()
        }
        val selection = wantedTypes.joinToString(" OR ") {
            "${MediaStore.Files.FileColumns.MEDIA_TYPE}=?"
        }
        val selectionArgs = wantedTypes.toTypedArray()
        val sortOrder = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC, ${MediaStore.Files.FileColumns._ID} DESC"
        contentResolver.query(
            MediaStore.Files.getContentUri("external"),
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val mediaTypeIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIndex)
                val mediaType = cursor.getInt(mediaTypeIndex)
                val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val baseUri = if (isVideo) {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                if (items.size >= 500) break
                items += GalleryMediaItem(
                    id = id,
                    uri = ContentUris.withAppendedId(baseUri, id),
                    displayName = cursor.getString(nameIndex) ?: "media_$id",
                    mimeType = cursor.getString(mimeIndex),
                    isVideo = isVideo
                )
            }
        }
        return items
    }

    companion object {
        private val PICKER_ACTIONS = setOf(
            Intent.ACTION_GET_CONTENT,
            Intent.ACTION_OPEN_DOCUMENT,
            Intent.ACTION_PICK,
            "android.provider.action.PICK_IMAGES",
            "android.intent.action.PICK_IMAGES",
            "android.media.action.IMAGE_CAPTURE",
            "android.media.action.VIDEO_CAPTURE",
            "android.media.action.STILL_IMAGE_CAMERA"
        )
    }
}
