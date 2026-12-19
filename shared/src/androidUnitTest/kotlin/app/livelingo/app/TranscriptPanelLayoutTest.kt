package app.livelingo.app

import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import app.livelingo.core.TranscriptChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-mdpi")
class TranscriptPanelLayoutTest {
    @Test fun fullScreenWithBackupActionAndNoCaptionsFitsNarrowWindow() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val view = ComposeView(activity.get())
            view.setContent {
                MaterialTheme {
                    TranscriptPanel("譯文", "繁體中文", null, TranscriptChannel.OUTPUT, Color.Black,
                        displayText = "", fullScreen = true, emptyHint = "還沒有字幕。",
                        backupAction = { SpeechBackupAction(video = true, auto = false) {} })
                }
            }
            activity.get().setContentView(view)
            view.measure(MeasureSpec.makeMeasureSpec(320, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY))
            view.layout(0, 0, 320, 400)
            assertEquals(400, view.height)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun startingCameraWithEmptySource() = measurePanels(active = true, camera = true)

    @Test fun startingAudioWithEmptySource() = measurePanels(active = true)

    @Test fun stoppingBeforeAnyCaptionsArrive() = measurePanels(active = false)

    @Test fun compactWindowPlacesBothEmptyPanelsInList() = measurePanels(active = true, height = 280)

    @Test fun longCaptionsStayWithinTheirPanels() = measurePanels(active = true, text = "字幕\n".repeat(100))

    private fun measurePanels(active: Boolean, camera: Boolean = false, height: Int = 600, text: String = "") {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val list = LazyListState()
            val view = ComposeView(activity)
            view.setContent {
                MaterialTheme {
                    Column(Modifier.fillMaxSize()) {
                        LiveContent(list, active, camera, size = 1, translation = { liveHeight ->
                            TranscriptPanel("譯文", "繁體中文", null, TranscriptChannel.OUTPUT,
                                Color.Black, displayText = text, liveHeight = liveHeight)
                        }) {
                            if (!active) item {
                                TranscriptPanel("譯文", "繁體中文", null, TranscriptChannel.OUTPUT,
                                    Color.Black, displayText = text)
                            }
                            item {
                                TranscriptPanel("原文", "英文", null, TranscriptChannel.INPUT,
                                    Color.Black, displayText = text)
                            }
                        }
                    }
                }
            }
            activity.setContentView(view)
            view.measure(MeasureSpec.makeMeasureSpec(360, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, height)
            val info = list.layoutInfo
            val pinned = active && height >= 300
            if (pinned) assertTrue(info.viewportSize.height in 1 until height)
            else assertEquals(height, info.viewportSize.height)
            assertEquals(if (pinned) 1 else 2, info.visibleItemsInfo.size)
            assertTrue(info.visibleItemsInfo.all { it.size in 1..height })
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
