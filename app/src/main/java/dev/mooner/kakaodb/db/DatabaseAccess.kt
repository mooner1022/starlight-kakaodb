package dev.mooner.kakaodb.db

import dev.mooner.kakaodb.core.DecoderOptions
import dev.mooner.kakaodb.core.sqlite.SessionFactory
import dev.mooner.kakaodb.rootd.KakaoLayout
import dev.mooner.kakaodb.rootd.Protocol
import dev.mooner.kakaodb.rootd.WalFiles
import dev.mooner.kakaodb.utils.tr
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.io.IOException

/**
 * How the plugin gets to read KakaoTalk's database files.
 *
 * KakaoTalk keeps them in its private data directory, so StarLight can't read them as they are. Each mode is a way
 * around that; [prepare] runs before every connection, off the main thread.
 */
interface DatabaseAccess {

    val mode: AccessMode

    /**
     * Gets the database files in [dir] ready to be opened with [sessionFactory], or tells why they can't be. They may
     * be in [dir] or in an account folder in it (KakaoTalk 26.10+), and in more than one of those: the folder to read
     * is chosen as [KakaoLayout.databaseDirs] tells, and [AccessResult.Ready.dir] says which it is.
     */
    fun prepare(dir: File): AccessResult

    /** Opens the sessions the decoder reads through. */
    val sessionFactory: SessionFactory

    /** Signals as the database files in [dir] change. May stay silent when watching isn't possible: polling covers that. */
    fun fileChanges(dir: File): Flow<Unit>

    companion object {
        /** [rootHelperApk] is where StarLight extracted the asset [RootAccess.HELPER_ASSET]. */
        fun of(mode: AccessMode, rootHelperApk: File): DatabaseAccess =
            when (mode) {
                AccessMode.DIRECT -> DirectAccess
                AccessMode.ROOT   -> RootAccess(rootHelperApk)
                AccessMode.SHARED -> SharedAccess()
            }
    }
}

enum class AccessMode(val key: String) {
    /** The files are already readable: permissions set by hand, a copy, or a system without SELinux (redroid). */
    DIRECT("direct"),
    /** A helper started with su opens the files where they are and the plugin queries it (see [RootAccess]). */
    ROOT("root"),
    SHARED("shared");

    companion object {
        fun of(key: String?): AccessMode =
            entries.firstOrNull { it.key == key } ?: DIRECT
    }
}

/** Why [name] isn't opened while its [missing] side files ("-wal", "-shm" or both) are gone: see [WalFiles]. */
internal fun walFilesMissing(name: String, missing: String): String =
    tr(
        "$name has no $missing, and opening it would create them in KakaoTalk's place: open KakaoTalk once, then connect again.",
        "$name 의 $missing 파일이 없어요. 지금 열면 카카오톡 대신 이 파일을 만들게 돼요. 카카오톡을 한 번 실행한 뒤 다시 연결하세요.",
    )

/**
 * What the log says about where the databases are read, when that isn't plainly [dir]: [found] are the folders they
 * could be read from ([dir] itself or account folders in it), the one read first. Several are there when KakaoTalk
 * holds several accounts, or was signed in with another account before.
 */
internal fun databaseFolderNotes(dir: File, found: List<File>): List<String> {
    val used = found.firstOrNull() ?: return emptyList()
    val notes = mutableListOf<String>()
    if (used != dir)
        notes += tr(
            "This KakaoTalk keeps its databases in an account folder: reading ${used.path}",
            "이 카카오톡은 데이터베이스를 계정 폴더에 둬요. ${used.path}을 읽어요.",
        )
    if (found.size > 1) {
        val others = found.drop(1).joinToString { it.path }
        notes += tr(
            "KakaoTalk's databases are in ${found.size} folders: ${used.path}, the most recently written, is read (not $others). To read an account folder whatever was written last, set the database folder to it.",
            "카카오톡 데이터베이스가 ${found.size}개 폴더에 있어요. 가장 최근에 쓰인 ${used.path}을 읽어요 (읽지 않는 폴더: $others). 최근 기록과 상관없이 특정 계정 폴더를 읽으려면 데이터베이스 폴더를 그 폴더로 지정하세요.",
        )
    }
    return notes
}

sealed class AccessResult {

    /**
     * The files can be read, in [dir]: the folder asked for, or the account folder in it that has them. [warnings] are
     * things that may still make the connection fail; [notes] tell how [dir] was found.
     */
    data class Ready(
        val dir: File,
        val warnings: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
    ) : AccessResult()

    /**
     * The files can't be read, for [reason]. [retryable]: it may pass by itself (KakaoTalk hasn't opened its database
     * yet, the helper isn't up...), so trying again later is worth it. Not when it takes the user, and trying again
     * would only run su on them once more.
     */
    data class Failed(val reason: String, val retryable: Boolean = true) : AccessResult()
}

private fun AccessResult.withNotes(notes: List<String>): AccessResult =
    if (this is AccessResult.Ready) copy(notes = this.notes + notes) else this

/** Reads the files as they are; only checks that this process can. */
object DirectAccess : DatabaseAccess {

    override val mode: AccessMode = AccessMode.DIRECT

    override val sessionFactory: SessionFactory = AndroidSqliteSession.factory

    /** Account folders are only found when this process can list [dir]. */
    override fun prepare(dir: File): AccessResult {
        val found = KakaoLayout.databaseDirs(dir)
        return checkReadable(found.firstOrNull() ?: dir).withNotes(databaseFolderNotes(dir, found))
    }

    override fun fileChanges(dir: File): Flow<Unit> =
        DatabaseWatcher.localChanges(dir)

    /**
     * Checks what SQLite needs for a read-only connection to a WAL database: the main files readable, the -wal files
     * readable, and the -shm files writable (readers take their locks there).
     */
    fun checkReadable(dir: File): AccessResult {
        for (name in listOf(DecoderOptions.MAIN_DB, DecoderOptions.SUB_DB)) {
            val file = File(dir, name)
            if (!file.exists())
                return AccessResult.Failed(
                    if (dir.canExecute()) tr("${file.path} doesn't exist", "${file.path} 파일이 없어요")
                    else tr("Can't access ${dir.path}: permission denied", "${dir.path}에 접근할 권한이 없어요")
                )
            if (!file.canRead())
                return AccessResult.Failed(tr("Can't read ${file.path}: permission denied", "${file.path}을 읽을 권한이 없어요"))
            WalFiles.missing(file)?.let { return AccessResult.Failed(walFilesMissing(name, it)) }
        }
        val warnings = buildList {
            for (name in listOf(DecoderOptions.MAIN_DB, DecoderOptions.SUB_DB)) {
                val wal = File(dir, "$name-wal")
                val shm = File(dir, "$name-shm")
                if (wal.exists() && !wal.canRead())
                    add(tr("Can't read ${wal.name}: recent messages will be missing", "${wal.name}을 읽을 수 없어 최근 메시지가 누락돼요"))
                if (shm.exists() && !shm.canWrite())
                    add(tr("${shm.name} isn't writable: SQLite may fail to open the database", "${shm.name}에 쓸 수 없어 DB 열기에 실패할 수 있어요"))
            }
            if (!dir.canRead())
                add(tr("Can't list ${dir.path}: changes are found by polling only", "${dir.path} 목록을 읽을 수 없어 주기적 확인으로만 변경을 감지해요"))
        }
        return AccessResult.Ready(dir, warnings)
    }
}

/**
 * Root mode, for Android 10+.
 *
 * Opening up file modes with su isn't enough there: SELinux MLS categories keep this app from reading another app's
 * data whatever the modes say, and relabelling KakaoTalk's files could lock KakaoTalk out of them. So a helper started
 * with su under app_process ([RootHelper], running dev.mooner.kakaodb.rootd.RootDaemon) opens the files where they
 * are, read-only, and the plugin queries it over a local socket. Nothing is copied: commits are seen as KakaoTalk
 * makes them, and the helper's inotify reports file changes. It also opens crypto_user_database (SQLCipher), where
 * newer KakaoTalk versions keep the friend list.
 */
class RootAccess(helperApk: File) : DatabaseAccess {

    private val apk = HelperApk(helperApk)

    override val mode: AccessMode = AccessMode.ROOT

    override val sessionFactory: SessionFactory = RootSqliteSession.factory(apk)

    /** Starts the helper (su may prompt the first time) and has it check the files. */
    override fun prepare(dir: File): AccessResult =
        try {
            RootHelper.connect(apk, RootHelper.SESSION_TIMEOUT_MILLIS).use { channel ->
                // The helper is this plugin's own, started from its asset.
                channel.prepareDatabases(dir, findsDatabases = true) { file ->
                    tr("${file.path} doesn't exist", "${file.path} 파일이 없어요")
                }
            }
        } catch (e: RootException) {
            AccessResult.Failed(e.message ?: e.toString(), retryable = e.retryable)
        } catch (e: IOException) {
            AccessResult.Failed(
                tr("The root helper stopped answering: ${e.message}", "루트 도우미가 응답하지 않아요: ${e.message}")
            )
        }

    override fun fileChanges(dir: File): Flow<Unit> =
        RootHelper.changes(apk, dir, DatabaseWatcher.WATCHED_FILES)

    companion object {
        /** The plugin asset holding the helper; pass StarlightPlugin.getAsset(HELPER_ASSET) to [DatabaseAccess.of]. */
        const val HELPER_ASSET = HelperApk.ASSET
    }
}

private val DB_FILES = listOf(DecoderOptions.MAIN_DB, DecoderOptions.SUB_DB)

/** The most folders a helper's answer is taken to list; more means the stream is out of step. */
private const val MAX_FOUND_DIRS = 1_000

/**
 * Has the helper on this channel (root or shared UID) check the databases of [dir], in the folder [databaseFolders]
 * finds them in. [missing] says that a file isn't there. Throws an [IOException] when the helper fails or goes away.
 */
internal fun RootChannel.prepareDatabases(dir: File, findsDatabases: Boolean, missing: (File) -> String): AccessResult {
    val folders = databaseFolders(dir, findsDatabases)
    val used = folders.used
    val masks = folders.masks
        ?: return AccessResult.Failed(tr("${used.path} doesn't exist", "${used.path} 폴더가 없어요"))
    return checkMasks(used, masks, missing).withNotes(databaseFolderNotes(dir, folders.found))
}

/**
 * Where a helper found the databases of a database folder: [found] as [KakaoLayout.databaseDirs] tells them, and
 * [used], the first of them or the database folder itself when there are none, with the helper's
 * [Protocol.FILE_EXISTS]... [masks] of its files by name. [masks] is null when [used] doesn't exist.
 */
internal class HelperFolders(val found: List<File>, val used: File, val masks: Map<String, Int>?)

/**
 * Asks the helper on this channel where the databases of [dir] are: in [dir] or in an account folder in it (KakaoTalk
 * 26.10+), whichever [KakaoLayout.databaseDirs] puts first.
 *
 * [findsDatabases]: the helper knows [Protocol.OP_FIND_DATABASES]. An installed shared UID helper may be older, and a
 * helper ends the connection on an op it doesn't know. Such a one is asked what it does know (see [foldersOfOlderHelper]).
 */
internal fun RootChannel.databaseFolders(dir: File, findsDatabases: Boolean): HelperFolders {
    val masks = checkFiles(dir)
        ?: return HelperFolders(emptyList(), dir, null)
    val found = if (findsDatabases) findFolders(Protocol.OP_FIND_DATABASES, dir) else foldersOfOlderHelper(dir, masks)
    val used = found.firstOrNull() ?: dir
    return HelperFolders(found, used, if (used == dir) masks else checkFiles(used))
}

/**
 * [KakaoLayout.databaseDirs] of [dir] as far as a helper from before [Protocol.OP_FIND_DATABASES] can tell, [masks]
 * being its answer for [dir] itself. It can't tell when [dir] was last written, so [dir] is read whenever it has both
 * databases, as such a helper's plugin did; but not for a KakaoTalk.db alone, which is what KakaoTalk 26.10 leaves there
 * before anyone signs in, next to the account folder it then uses.
 *
 * The account folders are only asked for when [dir] isn't enough: a helper from before those (KakaoTalk up to 26.9, all
 * it can serve) ends the connection on that op too.
 */
private fun RootChannel.foldersOfOlderHelper(dir: File, masks: Map<String, Int>): List<File> {
    if (masks.exist())
        return listOf(dir)
    val accounts = findFolders(Protocol.OP_FIND_ACCOUNTS, dir)
    val used = accounts.filter { checkFiles(it)?.exist() == true }
    return when {
        used.isNotEmpty() -> used
        (masks.getValue(DecoderOptions.MAIN_DB) and Protocol.FILE_EXISTS) != 0 -> listOf(dir)
        else -> accounts
    }
}

/** Whether every one of the files is there. */
private fun Map<String, Int>.exist(): Boolean =
    values.all { (it and Protocol.FILE_EXISTS) != 0 }

/** The helper's [Protocol.FILE_EXISTS]... mask of each of [names] in [dir]; null when [dir] doesn't exist. */
private fun RootChannel.checkFiles(dir: File, names: List<String> = DB_FILES): Map<String, Int>? {
    send(Protocol.OP_CHECK) {
        writeString(dir.path)
        writeNames(names)
    }
    expectOk()
    val exists = input.readBoolean()
    val masks = names.associateWith { input.readUnsignedByte() }
    return masks.takeIf { exists }
}

/**
 * Whether the helper sees crypto_user_database in [dir]: KakaoTalk before 25.4 has none, which isn't a failure to
 * open it. Every helper build answers this.
 */
internal fun RootChannel.hasUserDatabase(dir: File): Boolean =
    checkFiles(dir, listOf(DecoderOptions.USER_DB))?.exist() == true

/** The folders the helper answers [op] with for [dir]: [Protocol.OP_FIND_DATABASES] or [Protocol.OP_FIND_ACCOUNTS]. */
private fun RootChannel.findFolders(op: Int, dir: File): List<File> {
    send(op) { writeString(dir.path) }
    expectOk()
    val count = input.readInt()
    if (count !in 0..MAX_FOUND_DIRS)
        throw IOException("Bad folder count from the helper: $count")
    return List(count) { File(Protocol.readString(input)) }
}

private fun checkMasks(dir: File, masks: Map<String, Int>, missing: (File) -> String): AccessResult {
    for ((name, mask) in masks) {
        if ((mask and Protocol.FILE_EXISTS) == 0)
            return AccessResult.Failed(missing(File(dir, name)))
        // The helper would have to create them, as root (or KakaoTalk's UID) and with its own SELinux label: it refuses to.
        if ((mask and Protocol.FILE_UNSAFE) != 0) {
            val absent = listOfNotNull(
                "-wal".takeIf { (mask and Protocol.FILE_WAL) == 0 },
                "-shm".takeIf { (mask and Protocol.FILE_SHM) == 0 },
            ).joinToString(", ")
            return AccessResult.Failed(walFilesMissing(name, absent))
        }
    }
    return AccessResult.Ready(dir)
}
