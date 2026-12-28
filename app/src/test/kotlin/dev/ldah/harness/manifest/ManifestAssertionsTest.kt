package dev.ldah.harness.manifest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * D42 rung 1a: asserts the merged manifest read from the built debug APK
 * (aapt2 dump xmltree), not from the source manifest.
 */
class ManifestAssertionsTest {

    private data class Node(
        val name: String,
        val attrs: MutableMap<String, String>,
        val children: MutableList<Node> = mutableListOf(),
    )

    private fun localProperty(key: String): String? {
        val f = listOf(File("local.properties"), File("../local.properties"))
            .firstOrNull { it.isFile } ?: return null
        return f.readLines().firstOrNull { it.startsWith("$key=") }
            ?.substringAfter("=")?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun findAapt2(): File {
        val sdkRoots = listOfNotNull(
            System.getenv("ANDROID_HOME"),
            System.getenv("ANDROID_SDK_ROOT"),
            localProperty("sdk.dir"),
        ).filter { it.isNotBlank() }.map(::File)
        for (sdk in sdkRoots) {
            val dirs = File(sdk, "build-tools").listFiles()
                ?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()
            for (d in dirs) {
                val aapt2 = File(d, "aapt2")
                if (aapt2.isFile) return aapt2
            }
        }
        error("aapt2 not found. Set ANDROID_HOME or sdk.dir in local.properties.")
    }

    private fun apkFile(): File {
        val candidates = listOfNotNull(
            System.getProperty("ldah.apk"),
            "build/outputs/apk/debug/app-debug.apk",
            "app/build/outputs/apk/debug/app-debug.apk",
        ).map(::File)
        return candidates.firstOrNull { it.isFile }
            ?: error("Debug APK not found. Looked at: ${candidates.map { it.absolutePath }}")
    }

    private fun loadManifestTree(): Node {
        val apk = apkFile()
        val aapt2 = findAapt2()
        val p = ProcessBuilder(
            aapt2.absolutePath, "dump", "xmltree", "--file", "AndroidManifest.xml", apk.absolutePath,
        ).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        assertEquals("aapt2 dump xmltree failed:\n$out", 0, code)

        val root = Node("#root", mutableMapOf())
        val stack = ArrayDeque<Pair<Int, Node>>()
        stack.addLast(0 to root)
        for (raw in out.lines()) {
            val line = raw.trimEnd()
            val indent = line.length - line.trimStart().length
            val text = line.trim()
            when {
                text.startsWith("E: ") -> {
                    val name = text.removePrefix("E: ").substringBefore(" ").trim()
                    while (stack.size > 1 && stack.last().first >= indent) stack.removeLast()
                    val node = Node(name, mutableMapOf())
                    stack.last().second.children.add(node)
                    stack.addLast(indent to node)
                }
                text.startsWith("A: ") -> {
                    val attr = text.removePrefix("A: ").substringBefore(" (Raw:").trim()
                    val open = attr.indexOf("(0x")
                    val close = attr.indexOf(")", open)
                    val name: String
                    val value: String
                    if (open >= 0 && close > open) {
                        name = attr.substring(0, open).substringAfterLast(':')
                        value = attr.substring(close + 1).removePrefix("=")
                    } else {
                        name = attr.substringBefore("=").substringAfterLast(':')
                        value = attr.substringAfter("=", "")
                    }
                    while (stack.size > 1 && stack.last().first >= indent) stack.removeLast()
                    stack.last().second.attrs[name] = value.trim().removeSurrounding("\"")
                }
            }
        }
        // Make sure we really read the manifest of our package from the APK.
        val manifest = root.children.singleOrNull { it.name == "manifest" }
            ?: error("No manifest element in aapt2 output")
        assertEquals("dev.ldah.harness", manifest.attrs["package"])
        return root
    }

    private val tree: Node by lazy { loadManifestTree() }
    private val manifest: Node get() = tree.children.single { it.name == "manifest" }
    private val application: Node get() = manifest.children.single { it.name == "application" }
    private val services: List<Node> get() = application.children.filter { it.name == "service" }
    private val permissions: Set<String>
        get() = manifest.children.filter { it.name == "uses-permission" }
            .mapNotNull { it.attrs["name"] }.toSet()

    private fun attrOf(node: Node, key: String): String =
        node.attrs[key] ?: error("Attribute '$key' missing on <${node.name}>: ${node.attrs}")

    @Test
    fun sessionServiceIsSpecialUseOnly() {
        val session = services.single {
            attrOf(it, "name") == "dev.ldah.harness.session.HarnessSessionService"
        }
        assertEquals("0x40000000", attrOf(session, "foregroundServiceType"))
        val prop = session.children.single { it.name == "property" }
        assertEquals("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE", attrOf(prop, "name"))
        assertEquals("lab device automation harness session", attrOf(prop, "value"))

        val specialUse = services.filter { it.attrs["foregroundServiceType"] == "0x40000000" }
        assertEquals(
            listOf(
                "dev.ldah.harness.session.HarnessSessionService",
                // D71 B: the keep-alive foreground service that hosts the relay channel.
                "dev.ldah.harness.session.KeepAliveService",
                // D105 (Slice 22): presence foreground service for provisioned unattended units.
                "dev.ldah.harness.p2p.PresenceService",
            ),
            specialUse.map { attrOf(it, "name") },
        )
        val keepAlive = services.single { attrOf(it, "name") == "dev.ldah.harness.session.KeepAliveService" }
        val keepAliveProp = keepAlive.children.single { it.name == "property" }
        assertEquals("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE", attrOf(keepAliveProp, "name"))
    }

    @Test
    fun projectionServiceIsMediaProjectionOnly() {
        val projection = services.single {
            attrOf(it, "name") == "dev.ldah.harness.session.HarnessProjectionService"
        }
        assertEquals("0x00000020", attrOf(projection, "foregroundServiceType"))

        val mediaProjection = services.filter {
            val t = it.attrs["foregroundServiceType"] ?: ""
            t == "0x20" || t == "0x00000020"
        }
        assertEquals(
            listOf("dev.ldah.harness.session.HarnessProjectionService"),
            mediaProjection.map { attrOf(it, "name") },
        )
    }

    @Test
    fun foregroundServiceSpecialUsePermissionPresent() {
        assertTrue(
            "FOREGROUND_SERVICE_SPECIAL_USE missing: $permissions",
            permissions.contains("android.permission.FOREGROUND_SERVICE_SPECIAL_USE"),
        )
    }

    @Test
    fun queryAllPackagesAbsent() {
        assertFalse(
            "QUERY_ALL_PACKAGES must not be declared: $permissions",
            permissions.any { it == "android.permission.QUERY_ALL_PACKAGES" || it.endsWith(".QUERY_ALL_PACKAGES") },
        )
    }

    @Test
    fun accessibilityServiceIsBound() {
        val svc = services.single {
            attrOf(it, "name") == "dev.ldah.harness.persistence.HarnessAccessibilityService"
        }
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", attrOf(svc, "permission"))
    }

    @Test
    fun deviceAdminReceiverIsBound() {
        val receiver = application.children.filter { it.name == "receiver" }.single {
            attrOf(it, "name") == "dev.ldah.harness.persistence.HarnessDeviceAdminReceiver"
        }
        assertEquals("android.permission.BIND_DEVICE_ADMIN", attrOf(receiver, "permission"))
    }

    @Test
    fun presenceServiceAndBootReceiverAreDeclared() {
        val presence = services.single { attrOf(it, "name") == "dev.ldah.harness.p2p.PresenceService" }
        assertEquals("false", attrOf(presence, "exported"))
        assertEquals("0x40000000", attrOf(presence, "foregroundServiceType"))
        val boot = application.children.filter { it.name == "receiver" }.firstOrNull {
            attrOf(it, "name") == "dev.ldah.harness.provisioning.ProvisioningBootReceiver"
        } ?: error("ProvisioningBootReceiver missing from the merged manifest")
        assertEquals("true", attrOf(boot, "exported"))
        assertTrue(permissions.contains("android.permission.RECEIVE_BOOT_COMPLETED"))
        assertTrue(permissions.contains("android.permission.ACCESS_NETWORK_STATE"))
    }

    @Test
    fun onboardingJobServiceIsBound() {
        val job = services.single {
            attrOf(it, "name") == "dev.ldah.harness.onboarding.OnboardingJobService"
        }
        assertEquals("false", attrOf(job, "exported"))
        assertEquals("android.permission.BIND_JOB_SERVICE", attrOf(job, "permission"))
    }

    @Test
    fun handoffFileProviderAndDismissReceiverAreDeclared() {
        val providers = application.children.filter { it.name == "provider" }
        val provider = providers.firstOrNull {
            it.attrs["authorities"] == "dev.ldah.harness.handoff"
        } ?: error("FileProvider with authorities dev.ldah.harness.handoff missing: ${providers.map { it.attrs }}")
        assertEquals("androidx.core.content.FileProvider", attrOf(provider, "name"))
        assertEquals("false", attrOf(provider, "exported"))
        assertEquals("true", attrOf(provider, "grantUriPermissions"))
        val meta = provider.children.singleOrNull { it.name == "meta-data" }
            ?: error("FileProvider meta-data missing")
        assertEquals("android.support.FILE_PROVIDER_PATHS", attrOf(meta, "name"))
        val receiver = application.children.filter { it.name == "receiver" }.firstOrNull {
            attrOf(it, "name") == "dev.ldah.harness.handoff.HandoffDismissReceiver"
        } ?: error("HandoffDismissReceiver missing from the merged manifest")
        assertEquals("false", attrOf(receiver, "exported"))
    }

    @Test
    fun allowBackupIsFalse() {
        assertEquals("false", attrOf(application, "allowBackup"))
    }
}
