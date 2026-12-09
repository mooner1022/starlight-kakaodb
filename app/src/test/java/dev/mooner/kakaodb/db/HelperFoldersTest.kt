package dev.mooner.kakaodb.db

import dev.mooner.kakaodb.rootd.KakaoLayout
import dev.mooner.kakaodb.rootd.Protocol
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which folder a helper is asked to read, for each way KakaoTalk lays its databases out (see [KakaoLayout]), and for
 * the shared UID helpers that may be installed: this plugin's, and the ones earlier plugins left behind.
 */
class HelperFoldersTest {

    private lateinit var databases: File

    @BeforeTest
    fun setUp() {
        databases = File(Files.createTempDirectory("com.kakao.talk").toFile(), "databases").apply { mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        databases.parentFile.deleteRecursively()
    }

    private fun file(path: String, modified: Long? = null) {
        File(databases, path).apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(0))
            if (modified != null)
                setLastModified(modified)
        }
    }

    private fun account(folder: String, modified: Long) {
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        for (name in listOf("KakaoTalk.db", "KakaoTalk2.db"))
            for (suffix in listOf("", "-wal", "-shm"))
                file("$prefix$name$suffix", modified)
    }

    /** What a helper answers, by the ops it knows: it ends the connection on any other, as RootDaemon does. */
    private enum class Helper(vararg val ops: Int) {
        /** From before KakaoTalk 26.10's account folders. */
        BEFORE_ACCOUNTS(Protocol.OP_CHECK),
        /** Plugin 0.2.1 and 0.2.2. */
        BEFORE_DATABASES(Protocol.OP_CHECK, Protocol.OP_FIND_ACCOUNTS),
        CURRENT(Protocol.OP_CHECK, Protocol.OP_FIND_ACCOUNTS, Protocol.OP_FIND_DATABASES),
    }

    private fun serve(helper: Helper, input: DataInputStream, output: DataOutputStream) {
        while (true) {
            val op = try {
                input.readUnsignedByte()
            } catch (_: EOFException) {
                return
            }
            if (op !in helper.ops)
                return
            val dir = File(Protocol.readString(input))
            output.writeByte(Protocol.STATUS_OK)
            if (op == Protocol.OP_CHECK) {
                val names = List(input.readInt()) { Protocol.readString(input) }
                output.writeBoolean(dir.isDirectory)
                for (name in names) {
                    var mask = 0
                    if (File(dir, name).isFile)
                        mask = mask or Protocol.FILE_EXISTS
                    if (File(dir, "$name-wal").exists())
                        mask = mask or Protocol.FILE_WAL
                    if (File(dir, "$name-shm").exists())
                        mask = mask or Protocol.FILE_SHM
                    output.writeByte(mask)
                }
            } else {
                val found = if (op == Protocol.OP_FIND_DATABASES) KakaoLayout.databaseDirs(dir) else KakaoLayout.accountDirs(dir)
                output.writeInt(found.size)
                for (folder in found)
                    Protocol.writeString(output, folder.path)
            }
            output.flush()
        }
    }

    private fun folders(helper: Helper, dir: File = databases): HelperFolders =
        ask(helper) { channel -> channel.databaseFolders(dir, findsDatabases = helper == Helper.CURRENT) }

    private fun <T> ask(helper: Helper, question: (RootChannel) -> T): T {
        val requests = PipedOutputStream()
        val replies = PipedOutputStream()
        val helperInput = PipedInputStream(requests, 1 shl 16)
        val pluginInput = PipedInputStream(replies, 1 shl 16)
        val server = thread(isDaemon = true) {
            try {
                serve(helper, DataInputStream(helperInput), DataOutputStream(replies))
            } finally {
                runCatching { replies.close() }
                runCatching { helperInput.close() }
            }
        }
        return try {
            RootChannel.fromStreams(pluginInput, requests) { runCatching { requests.close() } }.use(question)
        } finally {
            server.join(5_000)
        }
    }

    private fun folder(name: String): File =
        if (name == ".") databases else File(databases, name)

    /** The helper reads [used], of the [found] folders (all of them, in order; "." is the databases folder). */
    private fun assertReads(used: String, found: List<String>, folders: HelperFolders, message: String? = null) {
        assertEquals(folder(used), folders.used, message)
        assertEquals(found.map(::folder), folders.found, message)
        val masks = assertNotNull(folders.masks, message)
        assertTrue(masks.values.all { (it and Protocol.FILE_EXISTS) != 0 }, message)
    }

    /** The helper finds no databases to read: [name] is what [used] lacks first. */
    private fun assertMissing(used: String, name: String, folders: HelperFolders, message: String? = null) {
        assertEquals(folder(used), folders.used, message)
        val masks = assertNotNull(folders.masks, message)
        assertEquals(name, masks.entries.first { (it.value and Protocol.FILE_EXISTS) == 0 }.key, message)
    }

    @Test
    fun `before 26-10, and for an account kept from then, every helper reads the databases folder`() {
        account("", modified = 1_000_000L)
        for (helper in Helper.entries)
            assertReads(".", listOf("."), folders(helper), "$helper")
    }

    @Test
    fun `the KakaoTalk_db a fresh 26-10 leaves in databases sends helpers to the account folder`() {
        file("KakaoTalk.db", modified = 9_000_000L)
        account("0123456789abcdef", modified = 1_000_000L)

        for (helper in listOf(Helper.CURRENT, Helper.BEFORE_DATABASES))
            assertReads("0123456789abcdef", listOf("0123456789abcdef"), folders(helper), "$helper")
        // It can't look into account folders at all: the caller tells the user to update it.
        assertFailsWith<IOException> { folders(Helper.BEFORE_ACCOUNTS) }
    }

    @Test
    fun `an account folder alone is read`() {
        account("acct", modified = 1_000_000L)
        for (helper in listOf(Helper.CURRENT, Helper.BEFORE_DATABASES))
            assertReads("acct", listOf("acct"), folders(helper), "$helper")
    }

    @Test
    fun `of an account left in databases and one in a folder, the one written last is read`() {
        account("", modified = 1_000_000L)
        account("acct", modified = 2_000_000L)
        assertReads("acct", listOf("acct", "."), folders(Helper.CURRENT))
        // Older helpers don't tell when databases was written: it is read as their plugins did.
        assertReads(".", listOf("."), folders(Helper.BEFORE_DATABASES))
        assertReads(".", listOf("."), folders(Helper.BEFORE_ACCOUNTS))

        file("KakaoTalk.db-wal", modified = 3_000_000L)
        assertReads(".", listOf(".", "acct"), folders(Helper.CURRENT))
    }

    @Test
    fun `an account folder an account has used is read before a later one without KakaoTalk2_db`() {
        file("new/KakaoTalk.db", modified = 2_000_000L)
        account("old", modified = 1_000_000L)
        for (helper in listOf(Helper.CURRENT, Helper.BEFORE_DATABASES))
            assertReads("old", listOf("old"), folders(helper), "$helper")
    }

    @Test
    fun `an account folder given as the database folder is read whatever the others hold`() {
        account("", modified = 3_000_000L)
        account("a1", modified = 1_000_000L)
        account("b2", modified = 2_000_000L)
        for (helper in Helper.entries)
            assertReads("a1", listOf("a1"), folders(helper, File(databases, "a1")), "$helper")
    }

    @Test
    fun `what is missing is told for the folder that would be read`() {
        for (helper in Helper.entries - Helper.BEFORE_ACCOUNTS)
            assertMissing(".", "KakaoTalk.db", folders(helper), "$helper")

        // Not signed in yet.
        file("KakaoTalk.db", modified = 2_000_000L)
        for (helper in Helper.entries - Helper.BEFORE_ACCOUNTS)
            assertMissing(".", "KakaoTalk2.db", folders(helper), "$helper")

        // Nor in an account folder: the one written last, which older helpers can't tell of the databases folder.
        file("acct/KakaoTalk.db", modified = 3_000_000L)
        assertMissing("acct", "KakaoTalk2.db", folders(Helper.CURRENT))
        assertMissing(".", "KakaoTalk2.db", folders(Helper.BEFORE_DATABASES))
    }

    @Test
    fun `every helper tells whether KakaoTalk has a crypto_user_database`() {
        // KakaoTalk before 25.4 has none: friends are all in KakaoTalk2.db, and not finding it isn't a failure.
        file("KakaoTalk.db")
        file("KakaoTalk2.db")
        for (helper in Helper.entries)
            assertFalse(ask(helper) { it.hasUserDatabase(databases) }, "$helper")
        file("crypto_user_database")
        for (helper in Helper.entries) {
            assertTrue(ask(helper) { it.hasUserDatabase(databases) }, "$helper")
            assertFalse(ask(helper) { it.hasUserDatabase(File(databases, "missing")) }, "$helper")
        }
    }

    @Test
    fun `a database folder that isn't there has nothing to check`() {
        val missing = File(databases, "missing")
        for (helper in Helper.entries) {
            val folders = folders(helper, missing)
            assertEquals(missing, folders.used, "$helper")
            assertNull(folders.masks, "$helper")
        }
    }
}
