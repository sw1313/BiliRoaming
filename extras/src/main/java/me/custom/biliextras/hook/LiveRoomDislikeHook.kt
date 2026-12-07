package me.custom.biliextras.hook

import android.app.Activity
import android.app.Dialog
import android.os.Handler
import android.os.Looper
import android.view.View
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
        val panelRows = panel.getDeclaredMethod("rq", List::class.java)
        val dismiss = panel.getMethod("dismiss")
        val next = pager.getMethod("j", Int::class.javaPrimitiveType)
        val getBizId = item.getMethod("b")
        val setBizId = item.getMethod("r", Int::class.javaPrimitiveType)
        val setTitle = item.getMethod("E", String::class.java)
        val itemConstructor = item.getDeclaredConstructor()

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
                val roomPager = activity.findViewById<View>(activity.window.decorView.hostId("rv_room_list"))
                if (!pager.isInstance(roomPager)) return@runCatching

                val context = homeFeedbackContext(current)
                roomsInFlight.add(current)
                requests.execute {
                    val sent = runCatching {
                        val call = feedback.invoke(api.value, current, current, "un_interest", "dislike",
                            context.page, context.index, "small_card_v1", context.source)!!
                        val response = call.javaClass.getMethod("execute").invoke(call)!!
                        val body = response.javaClass.getMethod("body").invoke(response)
                        val code = body?.javaClass?.getField("code")?.getInt(body)
                        check(code == 0) { "直播反馈失败（${code ?: response.javaClass.getMethod("code").invoke(response)}）" }
                    }
                    main.post {
                        roomsInFlight.remove(current)
                        if (!window.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                        sent.onFailure {
                            Log.e(it)
                            Toast.makeText(activity, "提交不感兴趣失败，请重试", Toast.LENGTH_SHORT).show()
                        }.onSuccess {
                            runCatching {
                                if (roomId.invoke(root) != current) return@runCatching
                                val menuView = panel.getMethod("getView").invoke(dialog) as? View ?: return@runCatching
                                val advance = Runnable {
                                    runCatching {
                                        if (activity.isFinishing || activity.isDestroyed ||
                                            roomId.invoke(root) != current || !roomPager.isAttachedToWindow
                                        ) return@runCatching
                                        val moved = next.invoke(roomPager, 1) == true
                                        Log.trace { "LiveRoomDislike: feedback accepted, advance=$moved" }
                                        Toast.makeText(activity,
                                            if (moved) "已标记不感兴趣" else "已标记不感兴趣，暂无下一间直播",
                                            Toast.LENGTH_SHORT).show()
                                    }.onFailure { Log.e(it) }
                                }
                                menuView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                                    override fun onViewAttachedToWindow(view: View) = Unit
                                    override fun onViewDetachedFromWindow(view: View) {
                                        view.removeOnAttachStateChangeListener(this)
                                        roomPager.post(advance)
                                    }
                                })
                                dismiss.invoke(dialog)
                                if (window.isShowing) window.dismiss()
                            }.onFailure { Log.e(it) }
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

    private fun homeFeedbackContext(roomId: Long): FeedbackContext {
        val model = synchronized(homeCards) { homeCards[roomId] } ?: return FeedbackContext(1, 0, 0)
        val card = model.javaClass.getMethod("a").invoke(model)!!
        return FeedbackContext(
            (model.javaClass.getMethod("getPageInSource").invoke(model) as Int) + 1,
            (model.javaClass.getMethod("getPageIndex").invoke(model) as Int) - 1,
            card.javaClass.getField("jumpFromExtend").getInt(card),
        )
    }

    private fun View.hostId(name: String) = resources.getIdentifier(name, "id", context.packageName)
    private data class FeedbackContext(val page: Int, val index: Int, val source: Int)

    companion object {
        const val PREF_KEY = "live_room_dislike"
        private const val PANEL_PACKAGE = "com.bilibili.bililive.room.ui.roomv3.settinginteractionpanel"
        private const val PLAY_SETTINGS_BIZ_ID = 1003
        private const val DISLIKE_BIZ_ID = -1003
    }
}
