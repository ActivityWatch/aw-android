package net.activitywatch.android

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SafMirrorBatchQueryTest {

    private class FakeSafNode(
        val id: String,
        val name: String,
        val isDir: Boolean,
        val size: Long = 0L,
        val lastModified: Long = 0L,
        val children: MutableList<FakeSafNode> = mutableListOf(),
        var extraBundle: Bundle = Bundle.EMPTY,
        val backingFile: File? = null,
    )

    private class CountingSafProvider(
        private val nodesById: MutableMap<String, FakeSafNode>,
        private val storageDir: File? = null,
    ) : ContentProvider() {
        val queries = AtomicInteger(0)
        val deletedIds = mutableListOf<String>()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queries.incrementAndGet()
            val path = uri.path.orEmpty()
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            if (path.endsWith("/children")) {
                val parentId = uri.pathSegments[uri.pathSegments.size - 2]
                val parent = nodesById[parentId]
                    ?: return MatrixCursor(cols)
                return MatrixCursor(cols).apply {
                    extras = parent.extraBundle
                    for (child in parent.children) {
                        addRow(cols.map { col -> columnValue(child, col) }.toTypedArray())
                    }
                }
            }
            val docId = DocumentsContract.getDocumentId(uri)
            val node = nodesById[docId] ?: return MatrixCursor(cols)
            return MatrixCursor(cols).apply {
                addRow(cols.map { col -> columnValue(node, col) }.toTypedArray())
            }
        }

        private fun columnValue(node: FakeSafNode, col: String): Any? = when (col) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> node.id
            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> node.name
            DocumentsContract.Document.COLUMN_MIME_TYPE ->
                if (node.isDir) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
            DocumentsContract.Document.COLUMN_SIZE -> node.backingFile?.length() ?: node.size
            DocumentsContract.Document.COLUMN_LAST_MODIFIED -> node.backingFile?.lastModified() ?: node.lastModified
            else -> null
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method == "android:createDocument") {
                @Suppress("DEPRECATION")
                val parentUri = extras?.getParcelable<Uri>("uri") ?: return null
                val mimeType = extras.getString(DocumentsContract.Document.COLUMN_MIME_TYPE) ?: return null
                val displayName = extras.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME) ?: return null
                val parentId = DocumentsContract.getDocumentId(parentUri)
                val parent = nodesById[parentId] ?: return null
                val newId = "$parentId/$displayName"
                val isDir = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                val backingFile = if (!isDir) {
                    storageDir?.let { File(it, newId.replace('/', '_')) }
                } else {
                    null
                }
                val node = FakeSafNode(
                    id = newId,
                    name = displayName,
                    isDir = isDir,
                    backingFile = backingFile,
                )
                parent.children.add(node)
                nodesById[newId] = node
                val createdUri = DocumentsContract.buildDocumentUriUsingTree(parentUri, newId)
                return Bundle().apply {
                    putParcelable("uri", createdUri)
                }
            }
            return super.call(method, arg, extras)
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val docId = DocumentsContract.getDocumentId(uri)
            val node = nodesById[docId] ?: throw FileNotFoundException("No node for $docId")
            val file = node.backingFile ?: throw FileNotFoundException("No backing file for $docId")
            file.parentFile?.mkdirs()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val id = DocumentsContract.getDocumentId(uri)
            deletedIds.add(id)
            return 1
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private fun allocateSyncInterface(app: Application): SyncInterface {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val sync = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafeField.get(null), SyncInterface::class.java) as SyncInterface
        SyncInterface::class.java.getDeclaredField("appContext").apply { isAccessible = true }.set(sync, app)
        return sync
    }

    @Test
    fun mirrorDirectory_queriesEachSafDirectoryOnceWhenFilesAreUpToDate() {
        val app = RuntimeEnvironment.getApplication()
        val root = kotlin.io.path.createTempDirectory("aw-saf-batch").toFile()
        try {
            val source = File(root, "sync").apply { mkdir() }
            val localHost = File(source, "pixel8").apply { mkdir() }
            val localDevice = File(localHost, "dev-1").apply { mkdir() }
            val db1 = File(localDevice, "sync.db").apply { writeText("db1-content") }
            val db2 = File(localDevice, "sync.db-wal").apply { writeText("wal-content") }

            val safDb1 = FakeSafNode("root/pixel8/dev-1/sync.db", "sync.db", false, db1.length(), 1_000L)
            val safDb2 = FakeSafNode("root/pixel8/dev-1/sync.db-wal", "sync.db-wal", false, db2.length(), 2_000L)
            val safDevice = FakeSafNode("root/pixel8/dev-1", "dev-1", true, children = mutableListOf(safDb1, safDb2))
            val safPeer = FakeSafNode("root/pixel8/peer-1", "peer-1", true)
            val safHost = FakeSafNode("root/pixel8", "pixel8", true, children = mutableListOf(safDevice, safPeer))
            val safRoot = FakeSafNode("root", "sync", true, children = mutableListOf(safHost))

            val nodes = listOf(safRoot, safHost, safDevice, safPeer, safDb1, safDb2).associateBy { it.id }.toMutableMap()
            val provider = CountingSafProvider(nodes)
            provider.onCreate()
            ShadowContentResolver.registerProviderInternal("com.example.saf.mirror", provider)

            val treeUri = DocumentsContract.buildTreeDocumentUri("com.example.saf.mirror", "root")
            val safDir = DocumentFile.fromTreeUri(app, treeUri)!!
            val sync = allocateSyncInterface(app)

            val previous = mapOf(
                "pixel8/dev-1/sync.db" to SafMirrorStamp(db1.length(), db1.lastModified(), safDb1.size, safDb1.lastModified),
                "pixel8/dev-1/sync.db-wal" to SafMirrorStamp(db2.length(), db2.lastModified(), safDb2.size, safDb2.lastModified),
            )
            val written = mutableMapOf<String, SafMirrorStamp>()
            val counts = intArrayOf(0, 0, 0)

            val mirror = SyncInterface::class.java.getDeclaredMethod(
                "mirrorDirectory", File::class.java, DocumentFile::class.java,
                String::class.java, Map::class.java, Map::class.java, IntArray::class.java,
            ).apply { isAccessible = true }

            provider.queries.set(0)
            mirror.invoke(sync, source, safDir, "", previous, written, counts)

            assertEquals(0, counts[0])
            assertEquals(0, counts[1])
            assertEquals(2, counts[2])
            // Exactly one query per mirrored directory (root, pixel8, dev-1) — zero per-child metadata queries.
            assertEquals(3, provider.queries.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteStaleSafHostnameDirs_listsRootOnceAndPreservesLoadingDirs() {
        val app = RuntimeEnvironment.getApplication()
        val deviceIdFile = File(app.filesDir, "device_id")
        try {
            android.provider.Settings.Global.putString(app.contentResolver, "device_name", "Pixel 8")
            deviceIdFile.writeText("dev-1")

            val loadingExtra = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            val legacyCandidate = legacyDeviceHostnames(app).first { it != "pixel_8" }
            val safLegacy = FakeSafNode(
                id = "root/$legacyCandidate",
                name = legacyCandidate,
                isDir = true,
                extraBundle = loadingExtra,
                children = mutableListOf(FakeSafNode("root/$legacyCandidate/peer", "peer", true)),
            )
            val safHost = FakeSafNode("root/pixel_8", "pixel_8", true)
            val safRoot = FakeSafNode("root", "sync", true, children = mutableListOf(safHost, safLegacy))

            val nodes = mutableMapOf(
                safRoot.id to safRoot,
                safHost.id to safHost,
                safLegacy.id to safLegacy,
            )
            val provider = CountingSafProvider(nodes)
            provider.onCreate()
            ShadowContentResolver.registerProviderInternal("com.example.saf.stale", provider)

            val treeUri = DocumentsContract.buildTreeDocumentUri("com.example.saf.stale", "root")
            val safDir = DocumentFile.fromTreeUri(app, treeUri)!!
            val mirroredHostUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "root/pixel_8")
            val mirroredHost = DocumentFile.fromSingleUri(app, mirroredHostUri)!!
            val sync = allocateSyncInterface(app)

            val deleteStale = SyncInterface::class.java.getDeclaredMethod(
                "deleteStaleSafHostnameDirs", DocumentFile::class.java, DocumentFile::class.java,
            ).apply { isAccessible = true }

            provider.queries.set(0)
            deleteStale.invoke(sync, safDir, mirroredHost)

            assertTrue("Loading legacy directory must not be deleted", provider.deletedIds.isEmpty())
            // 1 query for mirroredHostnameDir.name + 1 root listing + 1 completeness check on the matching legacy dir.
            assertEquals(3, provider.queries.get())
        } finally {
            deviceIdFile.delete()
            android.provider.Settings.Global.putString(app.contentResolver, "device_name", null)
        }
    }

    @Test
    fun mirrorDirectory_copiesIntoEmptyTreeAndSkipsOnSecondPass() {
        val app = RuntimeEnvironment.getApplication()
        val root = kotlin.io.path.createTempDirectory("aw-saf-copy").toFile()
        try {
            val source = File(root, "sync").apply { mkdir() }
            val localHost = File(source, "pixel8").apply { mkdir() }
            val localDevice = File(localHost, "dev-1").apply { mkdir() }
            val payload1 = "db1-payload".toByteArray()
            val payload2 = "wal-payload-12345".toByteArray()
            File(localDevice, "sync.db").writeBytes(payload1)
            File(localDevice, "sync.db-wal").writeBytes(payload2)

            val safStorage = File(root, "saf-storage").apply { mkdir() }
            val safRoot = FakeSafNode("root", "sync", true)
            val nodes = mutableMapOf(safRoot.id to safRoot)
            val provider = CountingSafProvider(nodes, storageDir = safStorage)
            provider.attachInfo(app, ProviderInfo().apply { authority = "com.example.saf.copy" })
            ShadowContentResolver.registerProviderInternal("com.example.saf.copy", provider)

            val treeUri = DocumentsContract.buildTreeDocumentUri("com.example.saf.copy", "root")
            val safDir = DocumentFile.fromTreeUri(app, treeUri)!!
            val sync = allocateSyncInterface(app)

            val mirror = SyncInterface::class.java.getDeclaredMethod(
                "mirrorDirectory", File::class.java, DocumentFile::class.java,
                String::class.java, Map::class.java, Map::class.java, IntArray::class.java,
            ).apply { isAccessible = true }

            val firstWritten = mutableMapOf<String, SafMirrorStamp>()
            val firstCounts = intArrayOf(0, 0, 0)
            mirror.invoke(sync, source, safDir, "", emptyMap<String, SafMirrorStamp>(), firstWritten, firstCounts)

            assertArrayEquals(intArrayOf(2, 0, 0), firstCounts)
            assertArrayEquals(payload1, nodes.getValue("root/pixel8/dev-1/sync.db").backingFile!!.readBytes())
            assertArrayEquals(payload2, nodes.getValue("root/pixel8/dev-1/sync.db-wal").backingFile!!.readBytes())
            assertEquals(setOf("pixel8/dev-1/sync.db", "pixel8/dev-1/sync.db-wal"), firstWritten.keys)

            val secondWritten = mutableMapOf<String, SafMirrorStamp>()
            val secondCounts = intArrayOf(0, 0, 0)
            provider.queries.set(0)
            mirror.invoke(sync, source, safDir, "", firstWritten, secondWritten, secondCounts)

            assertArrayEquals(intArrayOf(0, 0, 2), secondCounts)
            assertEquals(3, provider.queries.get())
            assertEquals(firstWritten, secondWritten)
        } finally {
            root.deleteRecursively()
        }
    }
}
