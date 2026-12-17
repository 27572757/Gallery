@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
    "SwallowedException",
    "EmptyCatchBlock"
)

package org.fossify.gallery.activities

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import java.io.File
import org.fossify.gallery.R
import org.fossify.gallery.helpers.PATH
import org.fossify.gallery.helpers.SHOW_ALL
import org.fossify.gallery.smartsearch.HebrewQueryExpander
import org.fossify.gallery.smartsearch.SmartEmbedder
import org.fossify.gallery.smartsearch.SmartIndexDb
import org.fossify.gallery.smartsearch.SmartIndexer
import org.fossify.gallery.smartsearch.SmartModel

/**
 * Smart search ("חיפוש חכם") — semantic photo search by content, in Hebrew
 * or English, fully on-device. Photos are indexed in the background by
 * [SmartIndexer]; search works on whatever has been indexed so far.
 */
@SuppressLint("SetTextI18n", "RtlSymmetry", "MissingPermission", "NotifyDataSetChanged")
@Suppress("MagicNumber", "LongMethod", "TooManyFunctions", "TooGenericExceptionCaught")
class SmartSearchActivity : SimpleActivity() {

    private data class ResultItem(val path: String, val score: Float)

    private val results = ArrayList<ResultItem>()
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var actionButton: Button
    private lateinit var searchInput: EditText
    private lateinit var emptyText: TextView
    private lateinit var adapter: ResultsAdapter
    private val handler = Handler(Looper.getMainLooper())
    private var downloading = false
    private var searching = false

    private val progressPoller = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        // pick up newly added photos automatically when the model is ready
        if (SmartModel.isDownloaded(this) && !SmartIndexer.isPaused(this)) {
            SmartIndexer.start(this)
        }
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        handler.post(progressPoller)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(progressPoller)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedButton(text: String): Button {
        return Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.rgb(0x1B, 0x6A, 0xC9))
            }
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(0x10, 0x14, 0x1C))
        }
        val statusBarHeight = resources.getIdentifier("status_bar_height", "dimen", "android")
            .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: dp(24)
        root.setPadding(dp(16), statusBarHeight + dp(8), dp(16), dp(12))

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = TextView(this).apply {
            text = getString(R.string.swipe_back)
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(dp(4), dp(8), dp(16), dp(8))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = getString(R.string.smart_search)
            textSize = 24f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        header.addView(back)
        header.addView(title)
        root.addView(header)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        searchInput = EditText(this).apply {
            hint = getString(R.string.smart_search_hint)
            setHintTextColor(Color.rgb(0x9A, 0xA7, 0xB8))
            setTextColor(Color.WHITE)
            textSize = 17f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.rgb(0x1E, 0x27, 0x36))
            }
            setPadding(dp(18), dp(10), dp(18), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    runSearch()
                    true
                } else {
                    false
                }
            }
        }
        val searchButton = roundedButton(getString(R.string.smart_search_button)).apply {
            setOnClickListener { runSearch() }
        }
        searchRow.addView(searchInput)
        searchRow.addView(searchButton)
        root.addView(searchRow)

        val examples = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(2))
        }
        for (example in listOf("משפחה בחתונה", "משפחה על החוף", "נוף ים", "בעלי חיים")) {
            val chip = TextView(this).apply {
                text = example
                textSize = 14f
                setTextColor(Color.rgb(0xC7, 0xD6, 0xEA))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.rgb(0x24, 0x31, 0x45))
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                val params = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                params.marginEnd = dp(8)
                layoutParams = params
                setOnClickListener {
                    searchInput.setText(example)
                    runSearch()
                }
            }
            examples.addView(chip)
        }
        root.addView(examples)

        statusText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.rgb(0xC7, 0xD6, 0xEA))
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(statusText)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            visibility = View.GONE
        }
        root.addView(progressBar)

        actionButton = roundedButton("").apply {
            visibility = View.GONE
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = dp(8)
            params.bottomMargin = dp(8)
            layoutParams = params
            setOnClickListener { onActionClicked() }
        }
        root.addView(actionButton)

        emptyText = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.rgb(0x9A, 0xA7, 0xB8))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(32), dp(16), dp(16))
            visibility = View.GONE
        }
        root.addView(emptyText)

        adapter = ResultsAdapter()
        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@SmartSearchActivity, 3)
            adapter = this@SmartSearchActivity.adapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(grid)
        return root
    }

    private fun refreshStatus() {
        if (!::statusText.isInitialized) return
        if (downloading) return
        if (!SmartModel.isDownloaded(this)) {
            statusText.text = getString(R.string.smart_model_needed, SmartModel.totalSizeMb())
            progressBar.visibility = View.GONE
            actionButton.visibility = View.VISIBLE
            actionButton.text = getString(R.string.smart_download_model)
            return
        }
        val progress = SmartIndexer.progress(this)
        val indexedInDb = try {
            SmartIndexDb(this).use { it.count() }
        } catch (e: Exception) {
            progress.indexed
        }
        when {
            progress.done && progress.total > 0 -> {
                statusText.text = getString(R.string.smart_index_done, indexedInDb)
                progressBar.visibility = View.GONE
                actionButton.visibility = View.GONE
            }
            progress.paused -> {
                statusText.text = getString(R.string.smart_index_paused, indexedInDb, progress.total)
                progressBar.visibility = View.VISIBLE
                progressBar.progress = percent(indexedInDb, progress.total)
                actionButton.visibility = View.VISIBLE
                actionButton.text = getString(R.string.smart_resume_indexing)
            }
            progress.running || progress.total > 0 -> {
                statusText.text = getString(R.string.smart_indexing_progress, indexedInDb, progress.total)
                progressBar.visibility = View.VISIBLE
                progressBar.progress = percent(indexedInDb, progress.total)
                actionButton.visibility = View.VISIBLE
                actionButton.text = getString(R.string.smart_pause_indexing)
            }
            else -> {
                statusText.text = getString(R.string.smart_index_not_started)
                progressBar.visibility = View.GONE
                actionButton.visibility = View.VISIBLE
                actionButton.text = getString(R.string.smart_start_indexing)
            }
        }
    }

    private fun percent(done: Int, total: Int): Int =
        if (total <= 0) 0 else (done * 1000L / total).toInt().coerceIn(0, 1000)

    private fun onActionClicked() {
        when {
            !SmartModel.isDownloaded(this) -> downloadModel()
            SmartIndexer.isPaused(this) -> {
                SmartIndexer.start(this)
                refreshStatus()
            }
            SmartIndexer.progress(this).running -> {
                SmartIndexer.pause(this)
                refreshStatus()
            }
            else -> {
                SmartIndexer.start(this)
                refreshStatus()
            }
        }
    }

    private fun downloadModel() {
        if (downloading) return
        downloading = true
        actionButton.visibility = View.GONE
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        statusText.text = getString(R.string.smart_downloading_model, 0)
        Thread {
            val ok = try {
                SmartModel.download(this) { downloaded, total ->
                    handler.post {
                        val pct = if (total > 0) (downloaded * 100 / total).toInt() else 0
                        statusText.text = getString(R.string.smart_downloading_model, pct)
                        progressBar.progress = pct * 10
                    }
                }
            } catch (e: Exception) {
                false
            }
            handler.post {
                downloading = false
                if (ok) {
                    Toast.makeText(this, R.string.smart_model_ready, Toast.LENGTH_SHORT).show()
                    SmartIndexer.start(this)
                } else {
                    Toast.makeText(this, R.string.smart_download_failed, Toast.LENGTH_LONG).show()
                }
                refreshStatus()
            }
        }.start()
    }

    private fun runSearch() {
        val query = searchInput.text?.toString()?.trim().orEmpty()
        if (query.isEmpty() || searching) return
        if (!SmartModel.isDownloaded(this)) {
            Toast.makeText(this, R.string.smart_model_needed_short, Toast.LENGTH_LONG).show()
            refreshStatus()
            return
        }
        searching = true
        emptyText.visibility = View.VISIBLE
        emptyText.text = getString(R.string.smart_searching)
        results.clear()
        adapter.notifyDataSetChanged()
        Thread {
            var embedder: SmartEmbedder? = null
            try {
                val prompts = HebrewQueryExpander.expand(query)
                embedder = SmartEmbedder(this)
                val queryVector = embedder.textEmbedding(prompts)
                val db = SmartIndexDb(this)
                val entries = db.loadAll()
                db.close()
                if (queryVector == null || entries.isEmpty()) {
                    handler.post {
                        searching = false
                        emptyText.text = getString(R.string.smart_no_index_yet)
                    }
                    return@Thread
                }
                val scored = entries.mapNotNull { entry ->
                    if (entry.vector.size != queryVector.size) {
                        null
                    } else {
                        var dot = 0f
                        for (i in queryVector.indices) dot += queryVector[i] * entry.vector[i]
                        ResultItem(entry.path, dot)
                    }
                }.sortedByDescending { it.score }
                val top = scored.take(300).filter { File(it.path).exists() }.take(150)
                handler.post {
                    searching = false
                    results.clear()
                    results.addAll(top)
                    adapter.notifyDataSetChanged()
                    emptyText.visibility = if (top.isEmpty()) View.VISIBLE else View.GONE
                    if (top.isEmpty()) {
                        emptyText.text = getString(R.string.smart_no_results)
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    searching = false
                    emptyText.visibility = View.VISIBLE
                    emptyText.text = getString(R.string.smart_search_error)
                }
            } finally {
                try {
                    embedder?.close()
                } catch (e: Exception) {
                    // ignore
                }
            }
        }.start()
    }

    private fun openResult(path: String) {
        Intent(this, ViewPagerActivity::class.java).apply {
            putExtra(PATH, path)
            putExtra(SHOW_ALL, false)
            startActivity(this)
        }
    }

    private inner class ResultsAdapter : RecyclerView.Adapter<ResultsAdapter.Holder>() {
        inner class Holder(val image: ImageView) : RecyclerView.ViewHolder(image)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val size = parent.width / 3
            val image = ImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(size, size)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setPadding(dp(2), dp(2), dp(2), dp(2))
            }
            return Holder(image)
        }

        override fun getItemCount(): Int = results.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = results[position]
            Glide.with(holder.image.context)
                .load(File(item.path))
                .centerCrop()
                .into(holder.image)
            holder.image.setOnClickListener { openResult(item.path) }
        }
    }
}
