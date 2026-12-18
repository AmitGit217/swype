package com.draven.phonecontroller

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Launch-crash contract (added after 0.3.14, which crashed on open):
 *  - every custom view inflated from res/layout must be a public View subclass with a public
 *    (Context, AttributeSet) constructor, otherwise LayoutInflater throws InflateException;
 *  - every activity / service / receiver / provider declared in AndroidManifest.xml must be a public
 *    class with a public no-arg constructor, otherwise the framework cannot create it.
 * Runs on the JVM against the compiled main classes (no emulator needed).
 */
class LayoutManifestContractTest {

    private val pkg = "com.draven.phonecontroller"

    private fun mainDir(): File =
        listOf(File("src/main"), File("app/src/main")).firstOrNull { it.isDirectory }
            ?: error("cannot find app/src/main from " + File(".").absolutePath)

    private fun parse(f: File) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(f)

    private fun load(name: String): Class<*>? = try {
        Class.forName(name, false, javaClass.classLoader)
    } catch (e: Throwable) { null }

    private fun isView(c: Class<*>): Boolean {
        var k: Class<*>? = c
        while (k != null) { if (k.name == "android.view.View") return true; k = k.superclass }
        return false
    }

    /** Custom view tags in layouts: dotted class names (com.x.Y) or <view class="...">. Framework tags have no dot. */
    private fun customViewTags(layoutDir: File): Map<String, String> {
        val found = linkedMapOf<String, String>()
        layoutDir.listFiles { f -> f.extension == "xml" }?.sorted()?.forEach { f ->
            val all = parse(f).getElementsByTagName("*")
            for (i in 0 until all.length) {
                val e = all.item(i) as Element
                val tag = e.tagName
                val cls = when {
                    tag == "view" -> e.getAttribute("class").ifEmpty { e.getAttributeNS("http://schemas.android.com/apk/res/android", "class") }
                    tag.contains('.') -> tag
                    else -> null
                } ?: continue
                if (cls.startsWith("android.") || cls.startsWith("androidx.") || cls.startsWith("com.google.android.")) continue
                found[cls] = f.name
            }
        }
        return found
    }

    @Test fun everyCustomViewInLayoutsCanBeInflated() {
        val layoutDir = File(mainDir(), "res/layout")
        assertTrue("res/layout missing", layoutDir.isDirectory)
        val tags = customViewTags(layoutDir)
        assertTrue("expected to find the updater pill in activity_main.xml", tags.containsKey("$pkg.UpdatePillView"))
        val problems = mutableListOf<String>()
        val ctx = load("android.content.Context")!!
        val attrs = load("android.util.AttributeSet")!!
        for ((name, file) in tags) {
            val c = load(name)
            if (c == null) { problems += "$file: <$name> class not found"; continue }
            if (!Modifier.isPublic(c.modifiers)) problems += "$file: $name is not public"
            if (Modifier.isAbstract(c.modifiers)) problems += "$file: $name is abstract"
            if (!isView(c)) problems += "$file: $name does not extend android.view.View"
            val ctor = try { c.getConstructor(ctx, attrs) } catch (e: NoSuchMethodException) { null }
            if (ctor == null || !Modifier.isPublic(ctor.modifiers))
                problems += "$file: $name has no public (Context, AttributeSet) constructor -> InflateException on launch"
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    @Test fun everyManifestComponentCanBeCreatedByTheFramework() {
        val manifest = File(mainDir(), "AndroidManifest.xml")
        assertTrue("AndroidManifest.xml missing", manifest.isFile)
        val doc = parse(manifest)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val problems = mutableListOf<String>()
        var checked = 0
        for (kind in listOf("activity", "activity-alias", "service", "receiver", "provider", "application")) {
            if (kind == "activity-alias") continue
            val nodes = doc.getElementsByTagName(kind)
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as Element
                var name = e.getAttributeNS(androidNs, "name")
                if (name.isEmpty()) continue
                if (name.startsWith(".")) name = pkg + name
                else if (!name.contains('.')) name = "$pkg.$name"
                if (!name.startsWith(pkg)) continue
                checked++
                val c = load(name)
                if (c == null) { problems += "<$kind $name>: class not found"; continue }
                if (!Modifier.isPublic(c.modifiers)) problems += "<$kind $name>: class is not public"
                if (Modifier.isAbstract(c.modifiers)) problems += "<$kind $name>: class is abstract"
                if (c.enclosingClass != null && !Modifier.isStatic(c.modifiers)) problems += "<$kind $name>: inner class cannot be created"
                val ctor = try { c.getConstructor() } catch (ex: NoSuchMethodException) { null }
                if (ctor == null || !Modifier.isPublic(ctor.modifiers)) problems += "<$kind $name>: no public no-arg constructor"
            }
        }
        assertTrue("expected at least 9 manifest components (incl. SwypeTileService)", checked >= 9)
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    /** Minified builds (debug is minified with R8) must keep XML-inflated view constructors. */
    @Test fun r8KeepsXmlInflatedViewConstructors() {
        val rules = File(mainDir(), "../../proguard-rules.pro").let { if (it.isFile) it else File(mainDir(), "../proguard-rules.pro") }
        assertTrue("proguard-rules.pro missing", rules.isFile)
        val text = rules.readText()
        assertTrue("proguard rules must keep (Context, AttributeSet) constructors of Views",
            text.contains("-keepclasseswithmembers class * extends android.view.View") &&
                text.contains("public <init>(android.content.Context, android.util.AttributeSet)"))
        assertTrue("proguard rules must keep TileService no-arg constructor",
            text.contains("-keep class * extends android.service.quicksettings.TileService { public <init>(); }"))
    }

    @Test fun quickSettingsTileManifestContract() {
        val manifest = File(mainDir(), "AndroidManifest.xml").readText()
        assertTrue("SwypeTileService missing from manifest", manifest.contains("android:name=\".SwypeTileService\""))
        assertTrue("SwypeTileService missing BIND_QUICK_SETTINGS_TILE permission",
            manifest.contains("android.permission.BIND_QUICK_SETTINGS_TILE"))
        assertTrue("SwypeTileService missing QS_TILE intent filter",
            manifest.contains("android.service.quicksettings.action.QS_TILE"))
    }
}
