package me.rerere.rikkahub.ui.floating

import android.app.Application
import android.content.Context
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.navigation3.runtime.NavKey
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlin.uuid.Uuid
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateListOf
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.pages.chat.ChatPage
import me.rerere.rikkahub.ui.theme.RikkahubTheme

private const val TAG = "ChatOverlayWindow"

/**
 * 自己实现的悬浮小窗。
 *
 * 和旧实现（FloatingX + 独立的精简 UI）不同：这里直接把全屏用的 composable（[content]）
 * 挂进一个系统级窗口，内容与全屏完全一致，只是窗口尺寸按比例缩小。
 *
 * 之所以要自己写：旧实现除了渲染另一套简化界面（所以「看不见东西」），
 * 还依赖库内的权限判断，误报时会 addView 抛异常直接闪退。
 */
class ChatOverlayWindow(private val context: Context) {

    // 悬浮窗里要放真正的 ChatPage，里面的 VM 需要 Application 级依赖，拿不到就当场失败，不做降级
    private val app: Application = context.applicationContext as? Application
        ?: error("ChatOverlayWindow 需要 Application context，实际收到 ${context.javaClass.name}")

    private var composeView: ComposeView? = null
    private var host: OverlayHost? = null

    /** 窗口占屏幕的比例，0.62 大致对应系统小窗的观感 */
    private val scale = 0.62f

    fun show(chatId: Uuid, content: @Composable (Uuid) -> Unit) {
        hide()
        val overlayHost = OverlayHost(app)
        val view = ComposeView(context).apply {
            setViewTreeLifecycleOwner(overlayHost)
            setViewTreeViewModelStoreOwner(overlayHost)
            setViewTreeSavedStateRegistryOwner(overlayHost)
            setContent { content(chatId) }
        }
        val metrics = context.resources.displayMetrics
        val params = WindowManager.LayoutParams(
            (metrics.widthPixels * scale).toInt(),
            (metrics.heightPixels * scale).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((metrics.widthPixels - metrics.widthPixels * scale) / 2f).toInt()
            y = (metrics.heightPixels * 0.10f).toInt()
        }
        try {
            overlayHost.attach()
            context.getSystemService(WindowManager::class.java).addView(view, params)
        } catch (e: Exception) {
            // 权限缺失、ROM 限制、令牌失效都在这里兜住，不让它带走进程
            Log.e(TAG, "添加悬浮窗失败", e)
            overlayHost.detach()
            return
        }
        composeView = view
        host = overlayHost
    }

    fun hide() {
        composeView?.let { view ->
            runCatching {
                context.getSystemService(WindowManager::class.java).removeView(view)
            }.onFailure { Log.w(TAG, "移除悬浮窗失败", it) }
        }
        composeView = null
        host?.detach()
        host = null
    }

    val isShowing: Boolean get() = composeView != null

    /**
     * 给 Compose 用的宿主。
     *
     * 悬浮窗不是 Activity，没有现成的 Lifecycle / ViewModelStore / SavedStateRegistry，
     * 三者缺一，setContent 就会崩或者内容不刷新，所以这里自己造一套。
     */
    private class OverlayHost(private val app: Application) :
        LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner, HasDefaultViewModelProviderFactory {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        override val viewModelStore = ViewModelStore()
        private val controller = SavedStateRegistryController.create(this)
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

        override val defaultViewModelProviderFactory: ViewModelProvider.Factory =
            ViewModelProvider.NewInstanceFactory()

        /**
         * Koin 的 ViewModel 工厂靠这两把 key 造 SavedStateHandle。
         * 不在这里塞进去，`ChatPage` 里的 VM（构造参数带 SavedStateHandle）会直接
         * 抛 InstanceCreationException，整个悬浮窗跟着崩。
         */
        override val defaultViewModelCreationExtras: CreationExtras = MutableCreationExtras().apply {
            set(SAVED_STATE_REGISTRY_OWNER_KEY, this@OverlayHost)
            set(VIEW_MODEL_STORE_OWNER_KEY, this@OverlayHost)
            set(APPLICATION_KEY, app)
        }

        fun attach() {
            controller.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun detach() {
            registry.currentState = Lifecycle.State.DESTROYED
            viewModelStore.clear()
        }
    }
}

/**
 * 悬浮窗里渲染的内容。
 *
 * 和全屏使用同一个 [ChatPage]，不做任何裁剪或简化，
 * 所以「小窗里看到的就是全屏界面缩小一版」。
 */
@Composable
fun ChatOverlayContent(chatId: Uuid) {
    RikkahubTheme {
        // 悬浮窗没有 NavDisplay，这里给一个独立的空栈，页面内的返回等操作不会影响主界面
        CompositionLocalProvider(
            LocalNavController provides remember { Navigator(mutableStateListOf<NavKey>()) },
        ) {
            ChatPage(
                id = chatId,
                text = null,
                files = emptyList(),
                // 悬浮窗里没有抽屉，也不具备完整的 ViewModel 宿主，跳过抽屉相关的 VM
                embedded = true,
            )
        }
    }
}
