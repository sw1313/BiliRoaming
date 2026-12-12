package me.custom.biliextras.sponsorblock

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.TextView
import kotlin.concurrent.thread

object SponsorBlockSettingsDialogs {

    fun showBlockLimit(context: Context, onChanged: () -> Unit = {}) {
        val editText = EditText(context).apply {
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(SponsorBlockPrefs.blockLimit.toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(context)
            .setTitle("最短片段时长")
            .setMessage("忽略短于此时长的片段，单位秒。")
            .setView(editText)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                SponsorBlockPrefs.setBlockLimit(editText.text.toString().toDoubleOrNull() ?: 0.0)
                onChanged()
            }
            .show()
    }

    fun showUserId(context: Context, onChanged: () -> Unit = {}) {
        val editText = EditText(context).apply {
            setSingleLine(false)
            setText(SponsorBlockPrefs.userId)
            setSelection(text.length)
        }
        AlertDialog.Builder(context)
            .setTitle("用户ID")
            .setView(editText)
            .setNeutralButton("随机") { _, _ ->
                SponsorBlockPrefs.resetUserId()
                onChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                SponsorBlockPrefs.setUserId(editText.text.toString())
                onChanged()
            }
            .show()
    }

    fun showServer(context: Context, onChanged: () -> Unit = {}) {
        val editText = EditText(context).apply {
            setSingleLine(true)
            setText(SponsorBlockPrefs.server)
            setSelection(text.length)
        }
        AlertDialog.Builder(context)
            .setTitle("空降助手服务器")
            .setMessage("默认服务器不可用时，片段查询会尝试备用主站。")
            .setView(editText)
            .setNeutralButton("恢复默认") { _, _ ->
                SponsorBlockPrefs.setServer(SponsorBlockPrefs.DEFAULT_SERVER)
                onChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                SponsorBlockPrefs.setServer(editText.text.toString())
                onChanged()
            }
            .show()
    }

    fun showCategory(context: Context, category: SponsorBlockCategory.Category, onChanged: () -> Unit = {}) {
        val items = arrayOf("跳过模式", "设置颜色", "重置颜色", category.description)
        val builder = AlertDialog.Builder(context)
        val rows = object : ArrayAdapter<String>(builder.context, android.R.layout.simple_list_item_1, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getView(position, convertView, parent) as TextView).apply {
                    val swatch = if (position == 1) colorSwatch(context, SponsorBlockPrefs.colorOf(category.id)) else null
                    compoundDrawablePadding = (8 * resources.displayMetrics.density).toInt()
                    setCompoundDrawablesRelative(swatch, null, null, null)
                }
            }
        }
        builder
            .setTitle(category.title)
            .setAdapter(rows) { _, which ->
                when (which) {
                    0 -> showCategoryMode(context, category, onChanged)
                    1 -> SponsorBlockColorPicker.show(context, category, onChanged)
                    2 -> {
                        SponsorBlockPrefs.resetColor(category.id)
                        onChanged()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun checkService(onFinished: () -> Unit = {}) {
        thread(name = "BiliExtrasSponsorBlockStatus") {
            SponsorBlockApi.checkStatus()
            SponsorBlockApi.userInfo()
            onFinished()
        }
    }

    private fun showCategoryMode(
        context: Context,
        category: SponsorBlockCategory.Category,
        onChanged: () -> Unit,
    ) {
        val modes = SponsorBlockCategory.SkipMode.entries.toTypedArray()
        val current = SponsorBlockPrefs.modeOf(category.id)
        AlertDialog.Builder(context)
            .setTitle(category.title)
            .setSingleChoiceItems(
                modes.map { it.title }.toTypedArray(),
                modes.indexOf(current),
            ) { dialog, which ->
                SponsorBlockPrefs.setMode(category.id, modes[which])
                dialog.dismiss()
                onChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

}
