package dev.kc4ca.doomshared.watcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit tests using verbatim Android 17 (xuanyuan) `logcat -b events` lines. */
class EventsLogParserTest {

    @Test
    fun `parses Android 17 chooser create event`() {
        val line = "11-26 17:54:53.464  3247  4461 I wm_create_activity: " +
            "[0,253435447,1175,com.android.intentresolver/.ChooserActivityLauncher," +
            "android.intent.action.CHOOSER,NULL,NULL,276856835]"

        assertEquals(
            EventsLogParser.Event.ChooserCreated(
                userId = 0,
                token = "253435447",
                componentPkg = "com.android.intentresolver",
            ),
            EventsLogParser.parseLine(line),
        )
    }

    @Test
    fun `parses Android 17 ACTION_SEND image target launch`() {
        val line = "11-26 17:54:54.539  3247  7553 I wm_create_activity: " +
            "[0,114382263,1176,com.openai.chatgpt/.MainActivity," +
            "android.intent.action.SEND,image/png,content://media/...,453509123]"

        assertEquals(
            EventsLogParser.Event.SendCreated(
                userId = 0,
                token = "114382263",
                targetPkg = "com.openai.chatgpt",
                mimeType = "image/png",
                dataPrefix = "content://media/...",
            ),
            EventsLogParser.parseLine(line),
        )
    }

    @Test
    fun `parses wm_new_intent ACTION_SEND for singleTask targets`() {
        val line = "11-26 17:54:54.539  3247  7553 I wm_new_intent: " +
            "[0,114382263,1176,com.whatsapp/.Main," +
            "android.intent.action.SEND,video/mp4,NULL,453509123]"

        assertEquals(
            EventsLogParser.Event.SendCreated(
                userId = 0,
                token = "114382263",
                targetPkg = "com.whatsapp",
                mimeType = "video/mp4",
                dataPrefix = "",
            ),
            EventsLogParser.parseLine(line),
        )
    }

    @Test
    fun `ignores non-media ACTION_SEND such as text shares`() {
        val line = "11-26 17:54:54.539  3247  7553 I wm_create_activity: " +
            "[0,114382263,1176,com.whatsapp/.ContactPicker," +
            "android.intent.action.SEND,text/plain,NULL,453509123]"

        assertNull(EventsLogParser.parseLine(line))
    }

    @Test
    fun `parses sysui_multi_action caller package`() {
        val line = "11-26 17:54:53.777  3247  3332 I sysui_multi_action: " +
            "[319,320,322,319,325,101805,757,761,758,7,759,2," +
            "806,com.android.intentresolver,871,com.android.intentresolver.ChooserActivityLauncher," +
            "904,com.android.systemui,905,0,945,73,1320,8,1321,5]"

        assertEquals(
            EventsLogParser.Event.ActivityCaller(
                launchedPkg = "com.android.intentresolver",
                callerPkg = "com.android.systemui",
            ),
            EventsLogParser.parseLine(line),
        )
    }

    @Test
    fun `parses Telegram singleTask wm_new_intent with ACTION_MAIN as ActivityLaunched`() {
        val line = "11-26 20:18:45.772  3247  3309 I wm_new_intent: " +
            "[0,4243694,1230,desu.inugram/org.telegram.messenger.DefaultIcon," +
            "android.intent.action.MAIN,NULL,NULL,270532608]"

        assertEquals(
            EventsLogParser.Event.ActivityLaunched(
                userId = 0,
                targetPkg = "desu.inugram",
                action = "android.intent.action.MAIN",
            ),
            EventsLogParser.parseLine(line),
        )
    }

    @Test
    fun `parses sysui_multi_action chooser mime hint`() {
        val line = "11-26 20:18:44.572 18805 18805 I sysui_multi_action: " +
            "[757,453,758,4,806,android.intent.action.SEND:image/png:]"

        assertEquals(
            EventsLogParser.Event.ChooserMime("image/png"),
            EventsLogParser.parseLine(line),
        )
    }

    @Test
    fun `parses wm_finish_activity`() {
        val line = "11-26 17:54:54.546  3247  4489 I wm_finish_activity: " +
            "[0,253435447,1175,com.android.intentresolver/.ChooserActivityLauncher,app-request]"

        assertEquals(
            EventsLogParser.Event.ActivityFinished(
                token = "253435447",
                componentPkg = "com.android.intentresolver",
            ),
            EventsLogParser.parseLine(line),
        )
    }
}
