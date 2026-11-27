package dev.narratr.ui

import androidx.compose.runtime.saveable.SaverScope
import dev.narratr.data.RetakePassage
import dev.narratr.data.SourcePosition
import dev.narratr.recording.CaptureMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureRequestSaverTest {
    @Test
    fun pendingPermissionRequestsKeepThePassageOrSampleTargetAcrossRecreation() {
        val scope = object : SaverScope {
            override fun canBeSaved(value: Any) = true
        }
        val passage = RetakePassage(SourcePosition("take:one", 123), SourcePosition("take:two", 456), "key")
        for (mode in listOf(CaptureMode.Append, CaptureMode.Retake(passage), CaptureMode.RoomTone("take:one", true))) {
            val saved = with(CaptureRequestSaver) { requireNotNull(scope.save(mode)) }
            assertEquals(mode, CaptureRequestSaver.restore(saved))
        }
        assertEquals(CaptureMode.Retake(), CaptureRequestSaver.restore("retake"))
        assertEquals(CaptureMode.RoomTone("take:one"), CaptureRequestSaver.restore("tone:take:one"))
        assertNull(CaptureRequestSaver.restore("retake:invalid"))
    }
}
