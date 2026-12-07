package me.custom.biliextras.hook

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import me.custom.biliextras.R
import me.custom.biliextras.utils.Log
import me.custom.biliextras.utils.ePrefs
import me.custom.biliextras.utils.hookMethod
import java.util.concurrent.Executors

/** Adds room-level feedback to the room's existing share and settings panel. */
class LiveRoomDislikeHook(classLoader: ClassLoader) : BaseHook(classLoader) {
    private val main = Handler(Looper.getMainLooper())
    private val requests = Executors.newSingleThreadExecutor()
    private val roomsInFlight = mutableSetOf<Long>()
    private var blockFeed: LiveRoomBlockFeed? = null
    private var dislikeIcon = 0

    // Reuse the native home card's feed context when the user entered from the live tab.
    private val homeCards = LinkedHashMap<Long, Any>()

    override fun startHook() {
        val panel = mClassLoader.loadClass("$PANEL_PACKAGE.LiveRoomSettingInteractionPanel")
        val item = mClassLoader.loadClass("$PANEL_PACKAGE.recyclerview.c")
        val pager = mClassLoader.loadClass(
            "com.bilibili.bililive.room.ui.roomv3.vertical.widget.LiveVerticalPagerView",
        )
        val apiType = mClassLoader.loadClass("com.bilibili.bililive.extension.api.home.HomeApiService")
        val generator = mClassLoader.loadClass("com.bilibili.bililive.infra.network.ApiServiceGenerator")
        val api = lazy {
            generator.getMethod("createService", Class::class.java).invoke(generator.getField("INSTANCE").get(null), apiType)
        }
        val feedback = apiType.methods.single { it.name == "feedback" && it.parameterCount == 8 }
        val roomModel = panel.getMethod("jp").returnType
        val roomId = roomModel.getDeclaredMethod("getRoomId").apply { isAccessible = true }
        val roomData = roomModel.getDeclaredMethod("M2").apply { isAccessible = true }
        val dataId = roomData.returnType.getMethod("getRoomId")
        val anchorId = roomData.returnType.getMethod("getAnchorId")
        val areaId = roomData.returnType.getMethod("getAreaId")
        val areaName = roomData.returnType.getMethod("getAreaName")
        val panelRows = panel.getDeclaredMethod("rq", List::class.java)
        val dismiss = panel.getMethod("dismiss")
        val next = pager.getMethod("j", Int::class.javaPrimitiveType)
        val getBizId = item.getMethod("b")
        val setBizId = item.getMethod("r", Int::class.javaPrimitiveType)
        val setTitle = item.getMethod("E", String::class.java)
        val itemConstructor = item.getDeclaredConstructor()

        runCatching { LiveRoomBlockFeed(mClassLoader, main).also { it.install() } }
            .onSuccess { blockFeed = it }.onFailure { Log.e(it) }
        captureHomeCards()
        item.hookMethod("g") { chain ->
            if (getBizId.invoke(chain.thisObject) == DISLIKE_BIZ_ID && dislikeIcon != 0) dislikeIcon
            else chain.proceed()
        }

        panelRows.hookMethod { chain ->
            val result = chain.proceed()
            if (!ePrefs.getBoolean(PREF_KEY, false)) return@hookMethod result
            runCatching {
                val root = panel.getMethod("getView").invoke(chain.thisObject) as? View ?: return@runCatching
                val list = root.findViewById<View>(root.hostId("rv_setting")) ?: return@runCatching
                val adapter = list.javaClass.getMethod("getAdapter").invoke(list) ?: return@runCatching
                val rows = adapter.javaClass.getMethod("getCopyItems").invoke(adapter) as? List<*> ?: return@runCatching
                val settingIndex = rows.indexOfFirst { it != null && getBizId.invoke(it) == PLAY_SETTINGS_BIZ_ID }
                if (settingIndex < 0 || rows.any { it != null && getBizId.invoke(it) == DISLIKE_BIZ_ID }) return@runCatching
                val activity = panel.getMethod("getActivity").invoke(chain.thisObject) as? Activity ?: return@runCatching
                val roomPager = activity.findViewById<View>(root.hostId("rv_room_list"))
                if (!pager.isInstance(roomPager)) return@runCatching
                dislikeIcon = root.resources.getIdentifier("ic_share_menu_dislike", "drawable", root.context.packageName)
                val row = itemConstructor.newInstance()
                setBizId.invoke(row, DISLIKE_BIZ_ID)
                setTitle.invoke(row, me.custom.biliextras.XposedInit.moduleRes.getString(R.string.live_room_dislike))
                adapter.javaClass.getMethod("setItems", List::class.java)
                    .invoke(adapter, rows.toMutableList().apply { add(0, row) })
            }.onFailure { Log.e(it) }
            result
        }

        val menuClick = mClassLoader.loadClass("${panel.name}\$g")
        val outerPanelField = menuClick.declaredFields.single { it.type == panel }.apply { isAccessible = true }
        menuClick.hookMethod("d", Int::class.javaPrimitiveType!!, String::class.java, item) { chain ->
            val entry = chain.args[2]
            if (entry == null || getBizId.invoke(entry) != DISLIKE_BIZ_ID) return@hookMethod chain.proceed()
            if (!ePrefs.getBoolean(PREF_KEY, false)) return@hookMethod null

            runCatching {
                val dialog = outerPanelField.get(chain.thisObject)
                val window = panel.getMethod("getDialog").invoke(dialog) as? Dialog ?: return@runCatching
                val activity = panel.getMethod("getActivity").invoke(dialog) as? Activity ?: return@runCatching
                val root = panel.getMethod("jp").invoke(dialog)
                val current = roomId.invoke(root) as Long
                if (current <= 0 || !window.isShowing || current in roomsInFlight) return@runCatching
                val roomPager = activity.findViewById<ViewGroup>(activity.window.decorView.hostId("rv_room_list"))
                if (!pager.isInstance(roomPager)) return@runCatching

                val home = homeFeedback(current)
                val data = roomData.invoke(root)
                val identity = if (data != null && dataId.invoke(data) == current) {
                    LiveRoomIdentity(current, anchorId.invoke(data) as Long, areaId.invoke(data) as Long,
                        areaName.invoke(data) as String, anchorName = blockFeed?.name(current).orEmpty())
                } else {
                    LiveRoomIdentity(current, anchorName = blockFeed?.name(current).orEmpty())
                }
                blockFeed?.remember(identity)

                showReasons(activity, feedbackChoices(identity, home.reasons)) { reasonDialog, choice, alsoBlock, setBusy ->
                    if (roomId.invoke(root) != current || !roomsInFlight.add(current)) return@showReasons
                    setBusy(true)
                    val rule = choice.rule
                    if (alsoBlock) LiveRoomBlockRules.add(rule)
                    // Look up already loaded pages while the feedback call is in flight.
                    var cachedPagesReady = !alsoBlock || blockFeed == null
                    var complete: (() -> Unit)? = null
                    if (!cachedPagesReady) blockFeed?.resolveExisting(roomPager, rule) {
                        cachedPagesReady = true
                        complete?.invoke()
                    }
                    requests.execute {
                        val sent = runCatching {
                            val call = feedback.invoke(api.value, current, choice.targetId, choice.idType, "dislike",
                                home.page, home.index, "small_card_v1", home.source)!!
                            val response = call.javaClass.getMethod("execute").invoke(call)!!
                            val body = response.javaClass.getMethod("body").invoke(response)
                            val code = body?.javaClass?.getField("code")?.getInt(body)
                            check(code == 0) {
                                "直播反馈失败（${code ?: response.javaClass.getMethod("code").invoke(response)}）"
                            }
                        }.onFailure { Log.e(it) }
                        main.post {
                            complete = finish@{
                                roomsInFlight.remove(current)
                                if (!reasonDialog.isShowing || !window.isShowing || activity.isFinishing ||
                                    activity.isDestroyed
                                ) return@finish
                                if (sent.isFailure && !alsoBlock) {
                                    setBusy(false)
                                    Toast.makeText(activity, "提交不感兴趣失败，请重试", Toast.LENGTH_SHORT).show()
                                    return@finish
                                }
                                runCatching {
                                    reasonDialog.dismiss()
                                    if (roomId.invoke(root) != current) return@runCatching
                                    val menuView = panel.getMethod("getView").invoke(dialog) as? View
                                    val advance = Runnable {
                                        runCatching {
                                            if (activity.isFinishing || activity.isDestroyed ||
                                                roomId.invoke(root) != current || !roomPager.isAttachedToWindow
                                            ) return@runCatching
                                            val moved = blockFeed?.advance(roomPager) ?: (next.invoke(roomPager, 1) == true)
                                            Log.trace {
                                                "LiveRoomDislike: ${choice.idType} accepted=${sent.isSuccess}, block=$alsoBlock, advance=$moved"
                                            }
                                            val status = when {
                                                sent.isFailure -> "已屏蔽，提交不感兴趣失败"
                                                alsoBlock -> "已标记不感兴趣并屏蔽"
                                                else -> "已标记不感兴趣"
                                            }
                                            Toast.makeText(activity, if (moved) status else "$status，暂无下一间直播",
                                                Toast.LENGTH_SHORT).show()
                                        }.onFailure { Log.e(it) }
                                    }
                                    dismissAndAdvance(menuView, roomPager, advance) {
                                        dismiss.invoke(dialog)
                                        if (window.isShowing) window.dismiss()
                                    }
                                }.onFailure { Log.e(it) }
                            }
                            if (cachedPagesReady) complete?.invoke()
                        }
                    }
                }
            }.onFailure { Log.e(it) }
            null
        }
    }

    private fun captureHomeCards() {
        val row = mClassLoader.loadClass("com.bilibili.bililive.extension.api.home.LiveHomeSmallCard")
        val wrapper = mClassLoader.loadClass("com.bilibili.bililive.extension.api.home.l")
        val id = row.getField("id")
        wrapper.getDeclaredConstructor(row).hookMethod { chain ->
            val result = chain.proceed()
            val room = id.getLong(chain.args[0])
            if (room > 0) synchronized(homeCards) {
                homeCards[room] = chain.thisObject
                if (homeCards.size > 128) homeCards.remove(homeCards.keys.first())
            }
            result
        }
    }

    private fun homeFeedback(roomId: Long): FeedbackContext {
        val model = synchronized(homeCards) { homeCards[roomId] } ?: return FeedbackContext(1, 0, 0)
        val card = model.javaClass.getMethod("a").invoke(model)!!
        val groups = card.javaClass.getField("feedback").get(card) as? List<*>
        val group = groups?.filterNotNull()?.firstOrNull { it.javaClass.getField("type").get(it) == "dislike" }
        val reasons = group?.javaClass?.getField("reasons")?.get(group) as? List<*>
        return FeedbackContext(
            (model.javaClass.getMethod("getPageInSource").invoke(model) as Int) + 1,
            (model.javaClass.getMethod("getPageIndex").invoke(model) as Int) - 1,
            card.javaClass.getField("jumpFromExtend").getInt(card),
            reasons.orEmpty().filterNotNull().associate { reason ->
                val type = reason.javaClass
                type.getField("idType").get(reason).toString() to HomeReason(
                    type.getField("id").getLong(reason), type.getField("name").get(reason) as? String ?: "",
                )
            },
        )
    }

    private fun feedbackChoices(room: LiveRoomIdentity, reasons: Map<String, HomeReason>): List<FeedbackChoice> =
        buildList {
            val up = reasons["anchor"]?.takeIf { room.uid <= 0 || it.targetId == room.uid }
            val uid = up?.targetId?.takeIf { it > 0 } ?: room.uid
            val name = up?.label?.substringAfter(':')?.trim().orEmpty().ifBlank { room.anchorName }
            if (uid > 0) add(FeedbackChoice("anchor", uid, LiveBlockRule(LiveBlockKind.UP, uid.toString(), name)))
            val area = reasons["area_id"]?.takeIf { room.areaId <= 0 || it.targetId == room.areaId }
            val areaId = area?.targetId?.takeIf { it > 0 } ?: room.areaId
            val areaName = room.areaName.ifBlank { area?.label?.substringAfter(':')?.trim().orEmpty() }
            if (areaId > 0) add(FeedbackChoice("area_id", areaId,
                LiveBlockRule(LiveBlockKind.AREA, areaId.toString(), areaName)))
            add(FeedbackChoice("un_interest", reasons["un_interest"]?.targetId ?: room.roomId,
                LiveBlockRule(LiveBlockKind.ROOM, room.roomId.toString(), name)))
        }

    private fun showReasons(
        activity: Activity,
        choices: List<FeedbackChoice>,
        onSelect: (AlertDialog, FeedbackChoice, Boolean, (Boolean) -> Unit) -> Unit,
    ) {
        val builder = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
        val context = builder.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()
        val accent = 0xFFFB7299.toInt()
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        val entries = choices.toMutableList()
        val rows = choices.map { choice ->
            TextView(context).apply {
                text = when {
                    choice.rule.kind == LiveBlockKind.ROOM -> "当前直播间"
                    choice.rule.needsAreaName -> "分区名称加载中…"
                    else -> choice.rule.displayText
                }
                isEnabled = !choice.rule.needsAreaName
                setTextColor(Color.WHITE)
                textSize = 16f
                minHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                val ripple = TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                if (ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
                body.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
        }
        val alsoBlock = CheckBox(context).apply {
            text = "同时屏蔽该项"
            setTextColor(0xFFD0CED5.toInt())
            buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, 0xFFAAA7B0.toInt()),
            )
            minHeight = dp(48)
            isChecked = ePrefs.getBoolean(LiveRoomBlockRules.ALSO_BLOCK_KEY, false)
            setOnCheckedChangeListener { _, checked ->
                ePrefs.edit().putBoolean(LiveRoomBlockRules.ALSO_BLOCK_KEY, checked).apply()
            }
            body.addView(this)
        }
        val dialog = builder.setTitle("不感兴趣")
            .setView(body).setNegativeButton(android.R.string.cancel, null).show()
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(0xFF18171F.toInt())
            cornerRadius = dp(16).toFloat()
        })
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        cancel.setTextColor(accent)
        rows.forEachIndexed { index, row ->
            row.setOnClickListener {
                onSelect(dialog, entries[index], alsoBlock.isChecked) { busy ->
                    rows.forEachIndexed { i, item -> item.isEnabled = !busy && !entries[i].rule.needsAreaName }
                    alsoBlock.isEnabled = !busy
                    cancel.isEnabled = !busy
                    dialog.setCancelable(!busy)
                    dialog.setCanceledOnTouchOutside(!busy)
                }
            }
        }
        val areaIndex = entries.indexOfFirst { it.rule.needsAreaName }
        if (areaIndex >= 0) {
            LiveRoomMetadataApi.loadAreaNames { names ->
                if (!dialog.isShowing) return@loadAreaNames
                val choice = entries[areaIndex]
                val row = rows[areaIndex]
                val name = names[choice.rule.value]
                if (name == null) {
                    row.text = "分区名称暂不可用"
                } else {
                    val entry = choice.copy(rule = choice.rule.copy(label = name))
                    entries[areaIndex] = entry
                    row.text = entry.rule.displayText
                    row.isEnabled = alsoBlock.isEnabled
                }
            }
        }
    }

    private fun dismissAndAdvance(view: View?, pager: View, advance: Runnable, dismiss: () -> Unit) {
        if (view?.isAttachedToWindow != true) {
            dismiss()
            pager.post(advance)
            return
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                pager.post(advance)
            }
        })
        dismiss()
    }

    private fun View.hostId(name: String) = resources.getIdentifier(name, "id", context.packageName)
    private data class FeedbackChoice(val idType: String, val targetId: Long, val rule: LiveBlockRule)
    private data class HomeReason(val targetId: Long, val label: String)
    private data class FeedbackContext(
        val page: Int, val index: Int, val source: Int, val reasons: Map<String, HomeReason> = emptyMap(),
    )

    companion object {
        const val PREF_KEY = "live_room_dislike"
        private const val PANEL_PACKAGE = "com.bilibili.bililive.room.ui.roomv3.settinginteractionpanel"
        private const val PLAY_SETTINGS_BIZ_ID = 1003
        private const val DISLIKE_BIZ_ID = -1003
    }
}
