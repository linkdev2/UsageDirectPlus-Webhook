package godau.fynn.usagedirectplus.activity

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.palette.graphics.Palette
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.madrapps.pikolo.listeners.SimpleColorSelectionListener
import godau.fynn.usagedirectplus.R
import godau.fynn.usagedirectplus.databinding.ActivityColorBinding
import godau.fynn.usagedirectplus.databinding.DialogColorPickerBinding
import godau.fynn.usagedirectplus.databinding.RowColorBinding
import godau.fynn.usagedirectplus.persistence.AppColor
import godau.fynn.usagedirectplus.persistence.HistoryDatabase
import godau.fynn.usagedirectplus.persistence.TimeAppColor
import godau.fynn.usagedirectplus.thread.AppInfoCache
import godau.fynn.usagedirectplus.webhook.WebhookConfig
import godau.fynn.usagedirectplus.webhook.WebhookConfigStore
import godau.fynn.usagedirectplus.webhook.WebhookSyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

class ColorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityColorBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityColorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        lifecycleScope.launch(Dispatchers.IO) {
            val timeAppColors = HistoryDatabase.get(this@ColorActivity).getAppColorDao().getTimeAppColors()
            withContext(Dispatchers.Main) {
                val lm = LinearLayoutManager(this@ColorActivity)
                binding.recyclerview.layoutManager = lm
                val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
                    override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) =
                        (rv.adapter as? ColorAdapter)?.onMove(vh.bindingAdapterPosition, target.bindingAdapterPosition) ?: false
                    override fun onSwiped(vh: RecyclerView.ViewHolder, dir: Int) {}
                    override fun getDragDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder) =
                        if ((vh as? ColorAdapter.ViewHolder)?.item?.appColor == null) 0 else super.getDragDirs(rv, vh)
                    override fun isLongPressDragEnabled() = false
                    override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                        super.clearView(rv, vh)
                        (rv.adapter as? ColorAdapter)?.onDragFinished()
                    }
                })
                touchHelper.attachToRecyclerView(binding.recyclerview)
                binding.recyclerview.adapter = ColorAdapter(this@ColorActivity, lifecycleScope, timeAppColors.toMutableList(), touchHelper)
                setResult(Activity.RESULT_OK)
                lifecycleScope.launch {
                    AppInfoCache.loadMissing(this@ColorActivity, timeAppColors.map { it.applicationId }) { idx, pkg ->
                        val row = lm.findViewByPosition(idx) ?: return@loadMissing
                        row.findViewById<ImageView>(R.id.app_icon)?.setImageDrawable(AppInfoCache.iconMap[pkg])
                        row.findViewById<TextView>(R.id.textview_package_name)?.text = AppInfoCache.nameMap[pkg]
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (::binding.isInitialized) binding.recyclerview.adapter = null
        super.onDestroy()
    }
}

internal class ColorAdapter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val content: MutableList<TimeAppColor>,
    private val touchHelper: ItemTouchHelper
) : RecyclerView.Adapter<ColorAdapter.ViewHolder>() {

    private val pendingDragPackages = LinkedHashSet<String>()

    override fun getItemCount(): Int = content.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        ViewHolder(RowColorBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = content[position]
        holder.item = item
        holder.binding.textviewPackageName.text = AppInfoCache.nameMap[item.applicationId] ?: item.applicationId
        holder.binding.appIcon.setImageDrawable(AppInfoCache.iconMap[item.applicationId])
        val hours = (item.totalTimeUsed / 3_600_000L).toInt()
        holder.binding.textviewTimeUsed.text = context.resources.getQuantityString(R.plurals.time_used_total_hours, hours, hours)
        holder.binding.textviewTimeUsed.visibility = if (hours > 0) View.VISIBLE else View.GONE
        val color = item.appColor
        if (color == null) {
            holder.binding.colorDisplay.background = ContextCompat.getDrawable(context, R.drawable.custom_light_square)
            holder.binding.dragHandle.visibility = View.INVISIBLE
        } else {
            holder.binding.colorDisplay.setBackgroundColor(color.color)
            holder.binding.dragHandle.visibility = View.VISIBLE
        }
    }

    fun onMove(from: Int, to: Int): Boolean {
        if (from !in content.indices || to !in content.indices || (to > 1 && content[to].appColor == null)) return false
        pendingDragPackages.add(content[from].applicationId)
        pendingDragPackages.add(content[to].applicationId)
        if (to > from) Collections.rotate(content.subList(from, to + 1), -1)
        else Collections.rotate(content.subList(to, from + 1), 1)
        notifyItemMoved(from, to)
        persistColors()
        return true
    }

    fun onDragFinished() {
        if (pendingDragPackages.isEmpty()) return
        val changed = pendingDragPackages.toList()
        pendingDragPackages.clear()
        val snapshot = setPriorities()
        scope.launch(Dispatchers.IO) {
            HistoryDatabase.get(context).getAppColorDao().updateExclusive(snapshot)
            enqueueColorMetadataSync(changed)
        }
    }

    internal fun setPriorities(): Array<AppColor> {
        val appColors = content.mapNotNull { it.appColor }.toTypedArray()
        var p = appColors.size
        for (c in appColors) c.priority = p--
        return appColors
    }

    private fun persistColors() {
        val snapshot = setPriorities()
        scope.launch(Dispatchers.IO) { HistoryDatabase.get(context).getAppColorDao().updateExclusive(snapshot) }
    }

    private fun enqueueColorMetadataSync(packages: Collection<String>) {
        if (packages.isEmpty()) return
        val webhookStore = WebhookConfigStore.of(context)
        val config = webhookStore.loadConfig()
        val nonExcluded = packages.filterNot { it in config.excludedPackages }
        if (nonExcluded.isEmpty()) return
        webhookStore.addPendingMetadataPackages(nonExcluded)
        if (config.enabled &&
            config.includeAppMetadata &&
            config.validate() is WebhookConfig.ValidationResult.Valid
        ) {
            WebhookSyncWorker.enqueueMetadataSync(context)
        }
    }

    private fun moveToFirstUncolored(
        item: TimeAppColor,
        changedPackage: String? = null,
        deleteColor: AppColor? = null
    ) {
        val oldPos = content.indexOf(item)
        if (oldPos < 0) return
        content.removeAt(oldPos)
        val targetPos = content.indexOfFirst { it.appColor == null }.let { if (it < 0) content.size else it }
        content.add(targetPos, item)
        notifyItemMoved(oldPos, targetPos)
        val snapshot = setPriorities()
        scope.launch(Dispatchers.IO) {
            val dao = HistoryDatabase.get(context).getAppColorDao()
            dao.updateExclusive(snapshot)
            if (deleteColor != null) {
                dao.delete(deleteColor)
            }
            if (changedPackage != null) {
                enqueueColorMetadataSync(listOf(changedPackage))
            }
        }
    }

    inner class ViewHolder(val binding: RowColorBinding) : RecyclerView.ViewHolder(binding.root) {
        lateinit var item: TimeAppColor

        init {
            binding.dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) touchHelper.startDrag(this)
                false
            }
            binding.content.setOnClickListener {
                showColorPicker(itemView.context, item,
                    onColorSet = { updated ->
                        binding.colorDisplay.setBackgroundColor(updated.appColor!!.color)
                        binding.dragHandle.visibility = View.VISIBLE
                        moveToFirstUncolored(updated, changedPackage = updated.applicationId)
                    },
                    onColorRemoved = { removed ->
                        binding.colorDisplay.background = ContextCompat.getDrawable(itemView.context, R.drawable.custom_light_square)
                        binding.dragHandle.visibility = View.INVISIBLE
                        moveToFirstUncolored(
                            item,
                            changedPackage = if (removed != null) item.applicationId else null,
                            deleteColor = removed
                        )
                    }
                )
            }
        }
    }

    companion object {
        private fun showColorPicker(context: Context, item: TimeAppColor, onColorSet: (TimeAppColor) -> Unit, onColorRemoved: (AppColor?) -> Unit) {
            val working = item.appColor?.let { AppColor(it) } ?: AppColor(
                item.applicationId, extractDefaultColor(drawableToBitmap(AppInfoCache.iconMap[item.applicationId]), context), 0
            )
            val dlg = DialogColorPickerBinding.inflate(LayoutInflater.from(context))
            dlg.appIcon.setImageDrawable(AppInfoCache.iconMap[working.applicationId])
            dlg.colorPicker.setColor(working.color)
            dlg.colorPicker.setColorSelectionListener(object : SimpleColorSelectionListener() {
                override fun onColorSelected(color: Int) { working.color = color }
            })
            MaterialAlertDialogBuilder(context)
                .setView(dlg.root)
                .setPositiveButton(R.string.confirm) { _, _ -> item.appColor = working; onColorSet(item) }
                .setNeutralButton(R.string.cancel, null)
                .setNegativeButton(R.string.uncolor) { _, _ -> val prev = item.appColor; item.appColor = null; onColorRemoved(prev) }
                .show()
        }

        @ColorInt
        private fun extractDefaultColor(bitmap: Bitmap, context: Context): Int {
            val color = Palette.from(bitmap).generate().getDominantColor(0xffffffff.toInt())
            if (color != 0xffffffff.toInt()) return color
            return context.getColor(when ((Math.random() * 4).toInt()) {
                1 -> R.color.notice_gray; 2 -> R.color.notice_green; 3 -> R.color.notice_red; else -> R.color.notice_blue
            })
        }

        internal fun drawableToBitmap(drawable: Drawable?): Bitmap {
            if (drawable == null) return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            if (drawable is BitmapDrawable && drawable.bitmap != null) return drawable.bitmap
            val w = drawable.intrinsicWidth.coerceAtLeast(1)
            val h = drawable.intrinsicHeight.coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(Canvas(bitmap))
            return bitmap
        }
    }
}
