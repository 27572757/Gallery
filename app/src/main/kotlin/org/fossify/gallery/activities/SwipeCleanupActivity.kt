@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
    "SwallowedException",
    "EmptyCatchBlock",
    "ComplexCondition",
    "NestedBlockDepth",
    "ReturnCount",
    "UnsafeCallOnNullableType",
    "ForbiddenComment",
    "CyclomaticComplexMethod",
    "LargeClass",
    "UnusedPrivateMember"
)

package org.fossify.gallery.activities

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.bumptech.glide.Glide
import java.io.File
import org.fossify.commons.extensions.deleteFiles
import org.fossify.commons.extensions.recycleBinPath
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.models.FileDirItem
import org.fossify.gallery.R
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.deleteDBPath
import org.fossify.gallery.extensions.movePathsInRecycleBin

/**
 * Swipe Cleanup ("ניקוי בהחלקה") — fast gallery cleanup added in this fork.
 * Swipe RIGHT = mark for deletion, swipe LEFT = keep.
 * Deletions are batched and executed through Fossify's existing
 * recycle-bin / delete flow when the user finishes.
 */
@SuppressLint(
    "ClickableViewAccessibility",
    "ContentDescription",
    "SetTextI18n",
    "RtlSymmetry",
    "MissingPermission",
    "Recycle",
    "CheckResult",
    "WrongThread"
)
@Suppress(
    "MagicNumber",
    "LongMethod",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
    "SwallowedException",
    "NestedBlockDepth",
    "ReturnCount"
)
class SwipeCleanupActivity : SimpleActivity() {

    private data class Item(val uri: Uri, val path: String, val name: String, val size: Long, val bucket: String)

    private val allItems = ArrayList<Item>()
    private var items = ArrayList<Item>()
    private val marked = ArrayList<Item>()
    private val history = ArrayList<Pair<Item, Boolean>>() // item to wasMarkedForDelete
    private var idx = 0
    private var kept = 0

    private lateinit var root: FrameLayout
    private lateinit var card: FrameLayout
    private lateinit var image: ImageView
    private lateinit var stampDelete: TextView
    private lateinit var stampKeep: TextView
    private lateinit var counter: TextView
    private lateinit var progress: ProgressBar
    private lateinit var hint: TextView
    private lateinit var albumScroll: ScrollView
    private lateinit var albumList: LinearLayout
    private lateinit var sessionUi: LinearLayout
    private lateinit var finishBtn: Button
    private lateinit var undoBtn: Button
    private var inSession = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        buildUi()
        loadMedia()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: String, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = dp(radius).toFloat()
        }

    private fun pillButton(text: String, color: String): Button = Button(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 17f
        isAllCaps = false
        background = rounded(color, 28)
        stateListAnimator = null
    }

    private fun buildUi() {
        root = FrameLayout(this)
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#1B1F27"), Color.parseColor("#0C0E12"))
        )

        val title = TextView(this).apply {
            text = getString(R.string.swipe_cleanup)
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        root.addView(title, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(18) })

        counter = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#B8C0CC"))
            gravity = Gravity.CENTER
        }
        root.addView(counter, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(58) })

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressDrawable = rounded("#0381FE", 4)
        }
        root.addView(progress, FrameLayout.LayoutParams(-1, dp(6), Gravity.TOP).apply {
            topMargin = dp(88); leftMargin = dp(24); rightMargin = dp(24)
        })

        // album picker
        albumList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(110), dp(18), dp(24))
        }
        albumScroll = ScrollView(this).apply { addView(albumList) }
        root.addView(albumScroll, FrameLayout.LayoutParams(-1, -1))

        // session card
        card = FrameLayout(this).apply {
            background = rounded("#232833", 28)
            elevation = dp(10).toFloat()
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(28).toFloat())
                }
            }
        }
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(image, FrameLayout.LayoutParams(-1, -1))
        stampDelete = stamp(getString(R.string.swipe_delete_stamp), "#E53935", Gravity.TOP or Gravity.END)
        stampKeep = stamp(getString(R.string.swipe_keep_stamp), "#2EAF5A", Gravity.TOP or Gravity.START)
        card.addView(stampDelete)
        card.addView(stampKeep)
        root.addView(card, FrameLayout.LayoutParams(-1, -1).apply {
            setMargins(dp(16), dp(108), dp(16), dp(176))
        })

        hint = TextView(this).apply {
            text = getString(R.string.swipe_cleanup_hint)
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded("#2A303C", 20)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        root.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(122)
        })

        sessionUi = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(18))
        }
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val deleteBtn = pillButton(getString(R.string.swipe_delete), "#C62828")
        val keepBtn = pillButton(getString(R.string.swipe_keep), "#2E7D32")
        deleteBtn.setOnClickListener { decide(true) }
        keepBtn.setOnClickListener { decide(false) }
        actions.addView(deleteBtn, LinearLayout.LayoutParams(0, dp(58), 1f).apply { marginEnd = dp(6) })
        actions.addView(keepBtn, LinearLayout.LayoutParams(0, dp(58), 1f).apply { marginStart = dp(6) })
        sessionUi.addView(actions)

        val secondary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        undoBtn = pillButton(getString(R.string.swipe_undo), "#3A4252").apply { textSize = 15f }
        finishBtn = pillButton("", "#8E24AA").apply { textSize = 15f }
        undoBtn.setOnClickListener { undo() }
        finishBtn.setOnClickListener { finishSession() }
        secondary.addView(undoBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        secondary.addView(finishBtn, LinearLayout.LayoutParams(0, dp(48), 1.6f).apply { marginStart = dp(6) })
        sessionUi.addView(secondary)
        root.addView(sessionUi, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        card.setOnTouchListener { _, event ->
            if (!inSession || idx >= items.size) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    card.translationX = dx
                    card.rotation = dx / 45f
                    val ratio = (kotlin.math.abs(dx) / dp(130)).coerceIn(0f, 1f)
                    stampDelete.alpha = if (dx > 0) ratio else 0f
                    stampKeep.alpha = if (dx < 0) ratio else 0f
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    card.performClick()
                    val dx = event.rawX - downX
                    when {
                        dx > dp(110) -> decide(true)   // swipe right = delete
                        dx < -dp(110) -> decide(false) // swipe left = keep
                        else -> resetCard()
                    }
                    true
                }
                else -> false
            }
        }

        setContentView(root)
        showSessionUi(false)
    }

    private var downX = 0f

    private fun stamp(text: String, color: String, gravity: Int): TextView = TextView(this).apply {
        this.text = text
        textSize = 24f
        setTextColor(Color.WHITE)
        setPadding(dp(16), dp(6), dp(16), dp(6))
        background = rounded(color, 16)
        alpha = 0f
        layoutParams = FrameLayout.LayoutParams(-2, -2, gravity).apply {
            setMargins(dp(18), dp(18), dp(18), 0)
        }
    }

    private fun showSessionUi(on: Boolean) {
        val v = if (on) View.VISIBLE else View.GONE
        card.visibility = if (on) View.VISIBLE else View.INVISIBLE
        hint.visibility = v
        sessionUi.visibility = v
        progress.visibility = v
        albumScroll.visibility = if (on) View.GONE else View.VISIBLE
    }

    private fun loadMedia() {
        counter.text = getString(R.string.swipe_loading)
        ensureBackgroundThread {
            val result = ArrayList<Item>()
            val uri = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.BUCKET_DISPLAY_NAME,
                MediaStore.Files.FileColumns.MEDIA_TYPE
            )
            val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?,?)"
            val args = arrayOf(
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
            )
            try {
                contentResolver.query(
                    uri, projection, selection, args,
                    "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val path = c.getString(1) ?: continue
                        if (!File(path).exists()) continue
                        val id = c.getLong(0)
                        val type = c.getInt(5)
                        val itemUri = if (type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                            android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                        } else {
                            android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        }
                        result.add(
                            Item(
                                itemUri, path,
                                c.getString(2) ?: File(path).name,
                                c.getLong(3),
                                c.getString(4) ?: getString(R.string.swipe_no_album)
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                // permission or provider issue: show empty state below
            }
            runOnUiThread {
                allItems.clear()
                allItems.addAll(result)
                showAlbums()
            }
        }
    }

    private fun showAlbums() {
        inSession = false
        showSessionUi(false)
        albumList.removeAllViews()
        if (allItems.isEmpty()) {
            counter.text = getString(R.string.swipe_no_media)
            return
        }
        counter.text = getString(R.string.swipe_pick_album)
        addAlbumButton(getString(R.string.swipe_all_media), allItems.size) { startSession(allItems) }
        val byBucket = allItems.groupBy { it.bucket }.entries.sortedByDescending { it.value.size }
        for ((bucket, bucketItems) in byBucket) {
            addAlbumButton(bucket, bucketItems.size) { startSession(ArrayList(bucketItems)) }
        }
    }

    private fun addAlbumButton(name: String, count: Int, onClick: () -> Unit) {
        val btn = pillButton("📁  $name  ($count)", "#232833").apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(20), 0, dp(20), 0)
            setOnClickListener { onClick() }
        }
        albumList.addView(btn, LinearLayout.LayoutParams(-1, dp(62)).apply { bottomMargin = dp(10) })
    }

    private fun startSession(sessionItems: ArrayList<Item>) {
        items = ArrayList(sessionItems)
        marked.clear()
        history.clear()
        idx = 0
        kept = 0
        inSession = true
        showSessionUi(true)
        showCurrent()
    }

    private fun showCurrent() {
        resetCard(instant = true)
        if (idx >= items.size) {
            counter.text = getString(R.string.swipe_done, kept, marked.size)
            progress.progress = 100
            image.setImageDrawable(null)
            updateFinishButton()
            return
        }
        counter.text = "${idx + 1} / ${items.size}   •   " +
            getString(R.string.swipe_marked_count, marked.size)
        progress.progress = if (items.isEmpty()) 0 else idx * 100 / items.size
        Glide.with(this).load(items[idx].uri).into(image)
        updateFinishButton()
    }

    private fun updateFinishButton() {
        finishBtn.text = if (marked.isEmpty()) {
            getString(R.string.swipe_finish)
        } else {
            getString(R.string.swipe_finish_delete, marked.size)
        }
        undoBtn.isEnabled = history.isNotEmpty()
        undoBtn.alpha = if (history.isEmpty()) 0.45f else 1f
    }

    private fun resetCard(instant: Boolean = false) {
        if (instant) {
            card.translationX = 0f
            card.rotation = 0f
        } else {
            card.animate().translationX(0f).rotation(0f).setDuration(160).start()
        }
        stampDelete.alpha = 0f
        stampKeep.alpha = 0f
    }

    private fun decide(delete: Boolean) {
        if (idx >= items.size) return
        val item = items[idx]
        history.add(item to delete)
        if (delete) marked.add(item) else kept++
        idx++
        val flyTo = if (delete) dp(700).toFloat() else -dp(700).toFloat()
        card.animate().translationX(flyTo).rotation(if (delete) 14f else -14f)
            .setDuration(180)
            .withEndAction { showCurrent() }
            .start()
    }

    private fun undo() {
        if (history.isEmpty()) return
        val (item, wasDelete) = history.removeAt(history.lastIndex)
        if (wasDelete) marked.remove(item) else kept--
        idx = (idx - 1).coerceAtLeast(0)
        showCurrent()
    }

    private fun finishSession() {
        if (marked.isEmpty()) {
            showAlbums()
            return
        }
        val toDelete = ArrayList(marked)
        marked.clear()
        history.clear()
        val fileDirItems = ArrayList(toDelete.map {
            FileDirItem(it.path, it.name, false, 0, it.size, File(it.path).lastModified())
        })
        // Same flow as MediaActivity.tryDeleteFiles: recycle bin first when enabled.
        if (config.useRecycleBin && !fileDirItems.first().path.startsWith(recycleBinPath)) {
            toast(getString(R.string.swipe_moving_to_bin, fileDirItems.size))
            movePathsInRecycleBin(ArrayList(fileDirItems.map { it.path })) { success ->
                if (success) {
                    deleteMarked(fileDirItems, toDelete)
                } else {
                    runOnUiThread { toast(org.fossify.commons.R.string.unknown_error_occurred) }
                }
            }
        } else {
            deleteMarked(fileDirItems, toDelete)
        }
        inSession = false
        counter.text = getString(R.string.swipe_deleting)
        showSessionUi(false)
        albumList.removeAllViews()
    }

    private fun deleteMarked(fileDirItems: ArrayList<FileDirItem>, deleted: List<Item>) {
        deleteFiles(fileDirItems) { success ->
            runOnUiThread {
                if (!success) {
                    toast(org.fossify.commons.R.string.unknown_error_occurred)
                } else {
                    toast(getString(R.string.swipe_deleted_count, deleted.size), Toast.LENGTH_LONG)
                }
                ensureBackgroundThread {
                    val useRecycleBin = config.useRecycleBin
                    fileDirItems.forEach {
                        if (it.path.startsWith(recycleBinPath) || !useRecycleBin) {
                            deleteDBPath(it.path)
                        }
                    }
                }
                allItems.removeAll(deleted.toSet())
                showAlbums()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (inSession) {
            if (marked.isNotEmpty()) {
                toast(getString(R.string.swipe_finish_first))
            } else {
                showAlbums()
            }
        } else {
            super.onBackPressed()
        }
    }
}
