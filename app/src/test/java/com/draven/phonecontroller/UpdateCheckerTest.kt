package com.draven.phonecontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    private fun v(s: String) = UpdateChecker.parseVersion(s)!!

    private fun release(tag: String, vararg assets: String, draft: Boolean = false, pre: Boolean = false) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"assets":[""" +
            assets.joinToString(",") { """{"name":"$it","state":"uploaded","size":22411233,"browser_download_url":"https://github.com/AmitGit217/swype/releases/download/$tag/$it"}""" } +
            "]}"

    @Test fun parsesTags() {
        assertEquals(UpdateChecker.Version(0, 3, 14), v("v0.3.14"))
        assertEquals(UpdateChecker.Version(0, 3, 14), v("0.3.14"))
        assertEquals(UpdateChecker.Version(0, 3, 14), v("Swype 0.3.14"))
        assertEquals(UpdateChecker.Version(0, 4, 0), v("v0.4"))
        assertEquals(UpdateChecker.Version(1, 0, 0), v("v1.0.0-rc1"))
        assertEquals("0.3.14", v("v0.3.14").toString())
    }

    @Test fun rejectsNonVersionTags() {
        assertNull(UpdateChecker.parseVersion("models-v1"))
        assertNull(UpdateChecker.parseVersion("models-v2"))
        assertNull(UpdateChecker.parseVersion("nightly"))
        assertNull(UpdateChecker.parseVersion(""))
        assertNull(UpdateChecker.parseVersion(null))
    }

    @Test fun comparesSemverNumerically() {
        assertTrue(v("0.3.14") > v("0.3.9"))
        assertTrue(v("0.10.0") > v("0.9.12"))
        assertTrue(v("1.0.0") > v("0.99.99"))
        assertEquals(0, v("0.3.13").compareTo(v("v0.3.13")))
        assertTrue(UpdateChecker.isNewer(v("0.3.14"), v("0.3.13")))
        assertFalse(UpdateChecker.isNewer(v("0.3.13"), v("0.3.13")))
        assertFalse(UpdateChecker.isNewer(v("0.3.12"), v("0.3.13")))
        assertFalse(UpdateChecker.isNewer(null, v("0.3.13")))
    }

    @Test fun parsesRealReleaseShape() {
        val r = UpdateChecker.parseRelease(release("v0.3.13", "Swype-0.3.13.apk"))!!
        assertEquals(v("0.3.13"), r.version)
        assertEquals("Swype-0.3.13.apk", r.apkName)
        assertEquals("https://github.com/AmitGit217/swype/releases/download/v0.3.13/Swype-0.3.13.apk", r.apkUrl)
        assertEquals(22411233L, r.size)
    }

    @Test fun skipsDraftsPrereleasesAndReleasesWithoutApk() {
        assertNull(UpdateChecker.parseRelease(release("v0.3.14", "Swype-0.3.14.apk", draft = true)))
        assertNull(UpdateChecker.parseRelease(release("v0.3.14", "Swype-0.3.14.apk", pre = true)))
        assertNull(UpdateChecker.parseRelease(release("models-v1", "Qwen3-1.7B.litertlm", "swype-voice-pack-v1.zip")))
        assertNull(UpdateChecker.parseRelease("not json"))
        assertNull(UpdateChecker.parseRelease("{}"))
    }

    @Test fun prefersSwypeApkWhenSeveral() {
        val r = UpdateChecker.parseRelease(release("v0.3.14", "other.apk", "Swype-0.3.14.apk"))!!
        assertEquals("Swype-0.3.14.apk", r.apkName)
    }

    @Test fun newestInListIgnoresModelsRelease() {
        val json = "[" + listOf(
            release("models-v1", "swype-voice-pack-v1.zip"),
            release("v0.3.9", "Swype-0.3.9.apk"),
            release("v0.3.14", "Swype-0.3.14.apk"),
            release("v0.3.15", "Swype-0.3.15.apk", draft = true),
            release("v0.3.12", "Swype-0.3.12.apk"),
        ).joinToString(",") + "]"
        assertEquals(v("0.3.14"), UpdateChecker.newestInList(json)!!.version)
        assertNull(UpdateChecker.newestInList("[]"))
    }

    @Test fun pillStateMachine() {
        var ui = UpdateChecker.Ui()
        assertEquals(UpdateChecker.Phase.HIDDEN, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Checked(null))
        assertEquals(UpdateChecker.Phase.HIDDEN, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Checked(v("0.3.14")))
        assertEquals(UpdateChecker.Phase.AVAILABLE, ui.phase)
        assertEquals("0.3.14", UpdateChecker.label(ui))
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Tap)
        assertEquals(UpdateChecker.Phase.DOWNLOADING, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Checked(null)) // a check while downloading doesn't hide it
        assertEquals(UpdateChecker.Phase.DOWNLOADING, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Progress(42))
        assertEquals("42%", UpdateChecker.label(ui))
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Failed)
        assertEquals(UpdateChecker.Phase.ERROR, ui.phase)
        assertEquals("Retry", UpdateChecker.label(ui))
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Tap) // retry
        assertEquals(UpdateChecker.Phase.DOWNLOADING, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Downloaded)
        assertEquals(UpdateChecker.Phase.READY, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Tap) // ready tap is handled by the installer, state unchanged
        assertEquals(UpdateChecker.Phase.READY, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.NeedsPermission)
        assertEquals(UpdateChecker.Phase.NEEDS_PERMISSION, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.PermissionGranted)
        assertEquals(UpdateChecker.Phase.READY, ui.phase)
        ui = UpdateChecker.reduce(ui, UpdateChecker.Event.Installed)
        assertEquals(UpdateChecker.Phase.HIDDEN, ui.phase)
    }

    @Test fun progressIsIgnoredOutsideDownload() {
        val ui = UpdateChecker.Ui(UpdateChecker.Phase.AVAILABLE, v("0.3.14"))
        assertEquals(ui, UpdateChecker.reduce(ui, UpdateChecker.Event.Progress(50)))
        assertEquals(ui, UpdateChecker.reduce(ui, UpdateChecker.Event.Downloaded))
    }
}
