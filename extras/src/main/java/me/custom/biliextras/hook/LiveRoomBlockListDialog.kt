package me.custom.biliextras.hook

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.Toast

internal object LiveRoomBlockListDialog {
    fun show(context: Context, onChanged: () -> Unit) {
        val list = ListView(context)
        val dialog = AlertDialog.Builder(context)
            .setTitle("直播推荐屏蔽列表")
            .setView(list)
            .setNeutralButton("添加", null)
            .setPositiveButton("完成", null)
            .create()

        fun refresh() {
            val rules = LiveRoomBlockRules.all()
            val labels = rules.map { it.displayText }.ifEmpty { listOf("暂无屏蔽项") }
            dialog.setMessage(if (rules.isEmpty()) "屏蔽项只用于直播间滑动推荐。" else "点选条目可删除屏蔽。")
            list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, labels)
            list.setOnItemClickListener { _, _, position, _ ->
                val rule = rules.getOrNull(position) ?: return@setOnItemClickListener
                AlertDialog.Builder(context)
                    .setTitle("删除屏蔽")
                    .setMessage(rule.displayText)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton("删除") { _, _ ->
                        LiveRoomBlockRules.remove(rule)
                        onChanged()
                        refresh()
                    }
                    .show()
            }
        }

        fun refreshAreaNames() {
            refresh()
            if (LiveRoomBlockRules.all().none { it.needsAreaName }) return
            LiveRoomMetadataApi.loadAreaNames {
                LiveRoomBlockRules.updateAreaNames(it)
                if (dialog.isShowing) refresh()
            }
        }

        refreshAreaNames()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val kinds = LiveBlockKind.entries
            AlertDialog.Builder(context)
                .setTitle("选择屏蔽类型")
                .setItems(kinds.map { it.title }.toTypedArray()) { _, position ->
                    showAdd(context, kinds[position]) {
                        onChanged()
                        refreshAreaNames()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun showAdd(context: Context, kind: LiveBlockKind, onAdded: () -> Unit) {
        val editor = EditText(context).apply {
            setSingleLine()
            inputType = if (kind == LiveBlockKind.AREA) InputType.TYPE_CLASS_TEXT else InputType.TYPE_CLASS_NUMBER
            hint = kind.inputHint
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("添加屏蔽 · ${kind.title}")
            .setView(editor)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("添加", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val rule = LiveBlockRule.manual(kind, editor.text.toString())
            if (rule == null) {
                editor.error = "请输入有效的${kind.inputHint}"
            } else if (!LiveRoomBlockRules.add(rule)) {
                Toast.makeText(context, "该条目已存在", Toast.LENGTH_SHORT).show()
            } else {
                dialog.dismiss()
                onAdded()
            }
        }
    }
}
