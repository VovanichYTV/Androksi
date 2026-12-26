package com.androksi

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import com.androksi.core.PathCheck
import com.androksi.ui.HomeScreen
import com.androksi.ui.SettingsScreen
import com.androksi.ui.ProjectPage
import com.androksi.ui.ProjectScreen
import com.androksi.ui.theme.AndroksiTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-rRU-w412dp-h915dp-port-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RenderTest {
    @Test fun screens() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val parent = activity.window.decorView
        fun capture(name: String) {
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val width = activity.resources.displayMetrics.widthPixels
            val height = activity.resources.displayMetrics.heightPixels
            parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            parent.layout(0, 0, width, height)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            parent.draw(Canvas(bmp))
            val image = File("build/screens/$name.png")
            image.parentFile!!.mkdirs()
            image.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue(image.length() > 20000)
        }
        capture("main")
        val sample = ProxyManager.UiState(
            running = true, secretHex = "fixture", upRate = 81102, downRate = 2563210,
            up = 891212, down = 79213442, responding = 3, media = 1, checked = true,
            chatCheck = PathCheck("WebSocket", 265), mediaCheck = PathCheck("Cloudflare", 409))
        activity.setContent {
            AndroksiTheme(true) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    HomeScreen(sample, emptyList(), {}, {}, {}, {}, {}, {})
                }
            }
        }
        capture("connected-sample")
        activity.setContent {
            AndroksiTheme(false) {
                Surface(color = MaterialTheme.colorScheme.background) { SettingsScreen({}, {}) }
            }
        }
        capture("settings")
        for (page in listOf(ProjectPage.ABOUT, ProjectPage.SUPPORT, ProjectPage.PRIVACY)) {
            activity.setContent {
                AndroksiTheme(true) {
                    Surface(color = MaterialTheme.colorScheme.background) { ProjectScreen(page, {}, {}) }
                }
            }
            capture(page.name.lowercase())
        }
        controller.pause().stop().destroy()
    }
    @Test fun onlyInterruptedSessionFromCurrentBootCanResume() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val key = android.provider.Settings.Global.BOOT_COUNT
        fun setBoot(count: Int) = android.provider.Settings.Global.putInt(app.contentResolver, key, count)
        val prefs = Prefs(app)
        setBoot(24)
        assertTrue(!prefs.shouldResume())
        prefs.wasRunning = true
        assertTrue(Prefs(app).shouldResume())
        prefs.wasRunning = false
        assertTrue(!Prefs(app).shouldResume())
        prefs.wasRunning = true
        setBoot(25)
        assertTrue(!Prefs(app).shouldResume())
    }
}
