package dev.mooner.kakaodb.core

import dev.mooner.kakaodb.core.crypto.KakaoCrypto
import dev.mooner.kakaodb.core.model.*
import dev.mooner.kakaodb.core.parser.*
import dev.mooner.kakaodb.core.schema.KakaoDatabase
import dev.mooner.kakaodb.core.schema.KakaoSchema
import dev.mooner.kakaodb.core.schema.KakaoTable
import dev.mooner.kakaodb.core.sqlite.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Reads the KakaoTalk database, detects new rows and turns them into [KakaoEvent]s.
 *
 * - Every database access runs on one dedicated thread: the session and the cache are not thread-safe.
 * - One read-only connection stays open, and `PRAGMA data_version` tells whether anything was committed.
 * - New messages are read as `_id > lastSeenPk` (rowid index; no count or OFFSET).
 */
class DatabaseDecoder(
    private val options: DecoderOptions,
    private val sessionFactory: SessionFactory,
    private val logger: CoreLogger = CoreLogger.None,
) : AutoCloseable {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kakaodb-decoder").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    val mainDBFile: File = File(options.baseDBPath, DecoderOptions.MAIN_DB)
    val subDBFile : File = File(options.baseDBPath, DecoderOptions.SUB_DB)

    // Accessed on the dispatcher only.
    private var mSession: ISqliteSession? = null
    private lateinit var schema: KakaoSchema
    private val cache = DataCache(options.roomCacheTtlMillis)
    private var lastSeenPk: Long = 0L
    private var lastMainVersion: Long = -1L
    private var lastDb2Version : Long = -1L
    private var lastResetCheckAt: Long = 0L

    /** Unknown feed types already told about (see reportUnknownFeed). */
    private val reportedFeedTypes = HashSet<Int>()

    /** Edits whose message KakaoTalk hasn't rewritten yet (see [PendingEdit]), the earliest first. */
    private val pendingEdits = ArrayList<PendingEdit>()

    // crypto_user_database, while it holds the friend list (see openUserDatabase). Accessed on the dispatcher only.
    private var mUserSession: ISqliteSession? = null
    private var userSchema: KakaoSchema? = null
    private var lastUserDbVersion: Long = -1L
    private var userDbRetryAt: Long = 0L

    @Volatile
    private var closed = false
    private var pollJob: Job? = null

    @Volatile
    var isOpen: Boolean = false
        private set

    @Volatile
    var selfID: Long = -1L
        private set

    @Volatile
    var selfName: String = ""
        private set

    /** Tables this KakaoTalk version doesn't have (known after [open]). */
    @Volatile
    var missingTables: List<String> = emptyList()
        private set

    /** Where the friend list comes from (known after [open]; changes when crypto_user_database fails or recovers). */
    @Volatile
    var friendSource: FriendSource = FriendSource.Db2
        private set

    private val mHealth = MutableStateFlow<DecoderHealth>(DecoderHealth.Ok)

    /**
     * Whether the connection works. When it breaks and can't be reopened, this is [DecoderHealth.Lost] until a later
     * attempt succeeds; the watch started by [start] keeps trying on its own.
     */
    val health: StateFlow<DecoderHealth> = mHealth.asStateFlow()

    /** Failed reopen attempts in a row. Accessed on the dispatcher only. */
    private var reconnectFailures = 0

    private val session: ISqliteSession
        get() = mSession ?: throw IllegalStateException("Database is not open")

    private val selfUser: SelfUserData
        get() = SelfUserData(selfID, selfName)

    private val chatLogs      get() = schema[KakaoTable.CHAT_LOGS]
    private val chatRooms     get() = schema[KakaoTable.CHAT_ROOMS]
    private val friends       get() = schema[KakaoTable.FRIENDS]
    private val openLinks     get() = schema[KakaoTable.OPEN_LINK]
    private val openProfiles  get() = schema[KakaoTable.OPEN_PROFILE]
    private val openMembers   get() = schema[KakaoTable.OPEN_CHAT_MEMBER]

    // ================================================================ lifecycle

    /**
     * Opens the database and resolves the user. Throws if it can't be opened.
     * Rows already in the database are history: only rows added after this are reported.
     */
    suspend fun open() {
        withContext(dispatcher) {
            check(!closed) { "Decoder is closed" }
            if (mSession != null)
                return@withContext
            openSession()
            lastSeenPk = currentMaxPk()
            // Just read: the look for a reset table (resetCheckDue) isn't due before its interval.
            lastResetCheckAt = System.currentTimeMillis()
            val (id, name) = resolveSelf()
            selfID = id
            selfName = name
            isOpen = true
            logger.info { "Decoder opened: self=$selfName($selfID), lastSeenPk=$lastSeenPk" }
        }
    }

    /**
     * Starts watching: each value of [triggers] checks the database for changes, and found events go to [sink] in
     * order. Triggers that arrive while a check runs are merged into one (conflate); a check reads everything since
     * the last one, so nothing is lost.
     */
    fun start(scope: CoroutineScope, triggers: Flow<*>, sink: suspend (KakaoEvent) -> Unit): Job {
        pollJob?.cancel()
        return scope.launch {
            merge(flowOf(Unit), triggers, reconnectTicks())
                .conflate()
                .collect {
                    val events = try {
                        db { pollChanges() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // While the connection is lost, connectionLost() already told why and when it retries.
                        if (mHealth.value !is DecoderHealth.Lost)
                            logger.error(e) { "Failed to process database changes: $e" }
                        emptyList()
                    }
                    for (event in events) {
                        try {
                            sink(event)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.error(e) { "Failed to handle ${event::class.simpleName}: $e" }
                        }
                    }
                    // Triggers coming meanwhile are merged (conflate) and checked once this is over.
                    delay(options.minPollSpacingMillis)
                }
        }.also { pollJob = it }
    }

    override fun close() {
        if (closed)
            return
        closed = true
        isOpen = false
        pollJob?.cancel()
        runCatching {
            executor.submit {
                runCatching { mSession?.close() }
                mSession = null
                closeUserDatabase()
            }.get(5, TimeUnit.SECONDS)
        }
        executor.shutdown()
    }

    /**
     * One tick when the next reopen attempt is due, while the connection is lost: file changes may not come then (a
     * root helper that died doesn't watch either), and polling may be off.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun reconnectTicks(): Flow<Unit> =
        mHealth.flatMapLatest { health ->
            if (health !is DecoderHealth.Lost)
                emptyFlow()
            else
                flow {
                    // A little late rather than early: an attempt before retryAt would be skipped.
                    delay((health.retryAt - System.currentTimeMillis()).coerceAtLeast(0L) + RECONNECT_TICK_MARGIN_MILLIS)
                    emit(Unit)
                }
        }

    // ================================================================ public queries

    fun getSelf(): SelfUserData = selfUser

    /**
     * A room. With [fresh], its row is read now rather than taken from the cache, which may hold counts and read
     * marks from minutes ago (see [DecoderOptions.roomCacheTtlMillis]): for callers that asked for the room itself.
     */
    suspend fun getRoom(roomId: Long, fresh: Boolean = false): RoomData? =
        cachedDb { room(roomId, fresh) }

    /** Every room, most recently active first. */
    suspend fun getRooms(): List<RoomData> =
        cachedDb { allRooms() }

    suspend fun getFriends(): List<NormalUserData> =
        cachedDb { allFriends() }

    /** A user; with [roomId] of an open chat, that room's open profile comes first. */
    suspend fun getUser(userId: Long, roomId: Long? = null): UserData? =
        cachedDb { resolveUserOrNull(userId, roomId?.let { room(it) }) }

    suspend fun getMembers(roomId: Long): List<UserData> =
        cachedDb { members(roomId) }

    suspend fun getOpenLinks(): List<OpenLinkData> =
        cachedDb { allOpenLinks() }

    /** Up to [limit] messages before [beforePk] (chat_logs._id), oldest first. */
    suspend fun getChats(roomId: Long, beforePk: Long? = null, limit: Int = 50): List<ChatData> =
        cachedDb { chats(roomId, beforePk ?: Long.MAX_VALUE, limit) }

    suspend fun getChat(roomId: Long, logId: Long): ChatData? =
        cachedDb { chatByLogId(roomId, logId) }

    /** Read watermarks of a room, read fresh (the cached room may be minutes old). */
    suspend fun getReadState(roomId: Long): ReadState? =
        db { readState(roomId) }

    // ================================================================ change detection

    /**
     * Reads what was added since the last poll. Every query here is a round trip to the helper in root and shared UID
     * modes, so the common cases take few: nothing committed to KakaoTalk.db is one query; a commit that added no
     * message (a read mark, a room's counts: most commits of a busy room) two, the data version and the rows; a new
     * message from someone known three, with db2's data version (four with crypto_user_database's).
     */
    private fun pollChanges(): List<KakaoEvent> {
        val mainVersion = session.dataVersion("main")
        if (mainVersion == lastMainVersion)
            return emptyList()
        if (!chatLogs.available) {
            lastMainVersion = mainVersion
            return emptyList()
        }

        // Where this poll has read up to. It becomes lastSeenPk (and mainVersion lastMainVersion) only once every row
        // is read and turned into events: when a query fails halfway, the retry after reconnecting (or the next poll)
        // reads them all again. Nothing is emitted before this returns, so nothing comes twice.
        var cursor = lastSeenPk
        var refreshed = false
        val events: MutableList<KakaoEvent> = arrayListOf()
        // Edits this poll found waiting, kept only once it is through: read again, its rows would add them again.
        val waiting = ArrayList<PendingEdit>()
        val sql = chatLogs.select("_id > ?", "ORDER BY _id LIMIT ?")
        while (true) {
            val rows = session.query(sql, cursor, options.batchSize, mapper = ::readLog)
            if (rows.isEmpty())
                break
            // The new rows' senders and rooms come from the cache: drop first what changed in the other databases.
            // Only now that there are rows: without any, nothing reads the cache, and the next read looks again.
            if (!refreshed) {
                refreshCaches()
                refreshed = true
            }
            cursor = rows.last().pk
            val chats = rows.mapNotNull(LogRow::chat)
            prefetchFriends(chats.map(ChatData::userId))
            for (chat in chats)
                collectEventsOrSkip(chat, events, waiting)
            if (rows.size < options.batchSize)
                break
        }

        if (cursor == lastSeenPk && resetCheckDue()) {
            // Nothing new: KakaoTalk committed something else (rooms, read receipts...), or the table was emptied.
            val maxPk = currentMaxPk()
            if (maxPk < lastSeenPk) {
                logger.warn { "chat_logs max _id went backwards ($lastSeenPk -> $maxPk). Was the database reset?" }
                cursor = maxPk
                cache.invalidateAll()
            }
        }
        // After this poll's rows, in which KakaoTalk may have told of the rewrite. A query per edit that waits: few do,
        // and not for long.
        val settled = pendingEdits.filter { settleEdit(it, events) }
        lastSeenPk = cursor
        lastMainVersion = mainVersion
        pendingEdits.removeAll(settled.toSet())
        pendingEdits += waiting
        return events
    }

    /**
     * Whether to look for a table that was emptied, which a poll that found no rows can't tell from one where nothing
     * was added. Commits without new rows are the most frequent ones, and the look is one more query for each, so it
     * runs once in a while ([DecoderOptions.resetCheckIntervalMillis]): a reset is noticed that much later.
     */
    private fun resetCheckDue(): Boolean {
        val now = System.currentTimeMillis()
        // Due also when the clock went back.
        if (now - lastResetCheckAt in 0 until options.resetCheckIntervalMillis)
            return false
        lastResetCheckAt = now
        return true
    }

    /**
     * Drops what the cache holds of KakaoTalk2.db, or of crypto_user_database while it holds the friend list, when
     * that was committed to since the last look (see [DataCache]). Runs before new rows are turned into events, and
     * before queries: nothing reads the cache in between, so there is no need to look on every poll.
     */
    private fun refreshCaches() {
        val db2Version = session.dataVersion("db2")
        if (db2Version != lastDb2Version) {
            if (lastDb2Version != -1L) {
                logger.debug { "KakaoTalk2.db changed ($lastDb2Version -> $db2Version), invalidating cache" }
                cache.invalidateDb2(friendsInDb2 = friends.available)
            }
            lastDb2Version = db2Version
        }
        checkUserDatabase()
    }

    /**
     * An edit (the MODIFY_MESSAGE feed [chat] in [room]) of the message [logId] to [revision], found at [since], which
     * KakaoTalk hasn't rewritten yet: the feed and the rewrite are separate writes, and the rewrite may be the later
     * one (KakaoTalk fetches what it doesn't have yet). Looked at again on every poll, see [settleEdit].
     */
    private class PendingEdit(val chat: ChatData, val room: RoomData, val logId: Long, val revision: Int?, val since: Long)

    /** A chat_logs row; [chat] is null when the row can't be read, which mustn't hold up the rows after it. */
    private class LogRow(val pk: Long, val chat: ChatData?)

    private fun readLog(row: Row): LogRow {
        val pk = row.long("_id") ?: 0L
        return try {
            LogRow(pk, row.toChatData())
        } catch (e: SessionException) {
            throw e
        } catch (e: RuntimeException) {
            logger.error(e) { "Skipping chat_logs row $pk, which can't be read: $e" }
            LogRow(pk, null)
        }
    }

    /**
     * [collectEvents], or nothing for [chat] when that fails for a reason of its own (a bug, odd data), which mustn't
     * hold up the rows after it either. A broken connection still fails the poll, to be read again.
     */
    private fun collectEventsOrSkip(chat: ChatData, out: MutableList<KakaoEvent>, waiting: MutableList<PendingEdit>) {
        val mark = out.size
        val waitingMark = waiting.size
        try {
            collectEvents(chat, out, waiting)
        } catch (e: SessionException) {
            throw e
        } catch (e: RuntimeException) {
            while (out.size > mark)
                out.removeAt(out.lastIndex)
            while (waiting.size > waitingMark)
                waiting.removeAt(waiting.lastIndex)
            logger.error(e) { "Skipping chat_logs row ${chat.pk} (log ${chat.id}): $e" }
        }
    }

    private fun collectEvents(chat: ChatData, out: MutableList<KakaoEvent>, waiting: MutableList<PendingEdit>) {
        val feed = chat.feed
        if (feed != null) {
            // A feed changes who is in the room: drop that room and its affected members only.
            cache.invalidateRoom(chat.chatId)
            for (member in feed.allMembers)
                cache.invalidateOpenMember(chat.chatId, member.userId)
        }

        val room = room(chat.chatId) ?: fallbackRoom(chat.chatId)
        chat.user = resolveUser(chat.userId, room)
        logger.debug { "[${room.name}] ${chat.user?.name}(${chat.userId}): ${chat.message}" }

        out += KakaoEvent.LogCreated(chat, room)
        if (chat.type != ChatType.FEED) {
            out += KakaoEvent.MessageCreated(chat, room)
            return
        }
        if (feed == null) {
            logger.debug { "Unreadable feed in ${room.name}: ${chat.message}" }
            return
        }
        if (feed.fieldsUnreadable)
            logger.warn { "Feed in ${room.name} with fields that can't be read, reported as a feed only: ${chat.message}" }
        out += KakaoEvent.Feed(chat, room, feed)
        collectFeedEvents(chat, room, feed, out, waiting)
    }

    private fun collectFeedEvents(
        chat: ChatData, room: RoomData, feed: FeedData, out: MutableList<KakaoEvent>, waiting: MutableList<PendingEdit>,
    ) {
        fun membersOf(list: List<FeedData.FeedMember>) =
            list.distinctBy(FeedData.FeedMember::userId).map { member(it, room) }

        when (val type = feed.feedType) {
            FeedType.DELETE_TO_ALL -> {
                val logId = feed.logId ?: return
                out += KakaoEvent.MessageDeleted(chat, room, logId, chatByLogId(chat.chatId, logId))
            }
            FeedType.MODIFY_MESSAGE -> {
                val logId = feed.logId ?: return
                val edit = PendingEdit(chat, room, logId, feed.targetRevision, System.currentTimeMillis())
                if (!settleEdit(edit, out, mayWait = pendingEdits.size + waiting.size < MAX_PENDING_EDITS))
                    waiting += edit
            }
            FeedType.OPENLINK_REWRITE_FEED, FeedType.MESSAGE_COVERED -> {
                // Never the feed itself, whose own id a feed's logId may be.
                val ids = feed.targetLogIds.filter { it != chat.id }
                if (ids.isNotEmpty())
                    out += KakaoEvent.MessageHidden(chat, room, ids, ids.mapNotNull { chatByLogId(chat.chatId, it) })
            }
            FeedType.INVITE, FeedType.OPENLINK_JOIN -> {
                val joined = membersOf(feed.members + listOfNotNull(feed.member))
                if (joined.isNotEmpty())
                    out += KakaoEvent.MembersJoined(
                        chat, room, joined,
                        inviter = feed.inviter?.let { member(it, room) },
                        isOpenLinkJoin = type == FeedType.OPENLINK_JOIN,
                    )
            }
            FeedType.LEAVE, FeedType.SECRET_LEAVE, FeedType.LOCAL_LEAVE,
            FeedType.OPENLINK_KICKED, FeedType.CHANNEL_KICKED -> {
                val target = feed.member
                    ?: feed.members.firstOrNull()
                    ?: FeedData.FeedMember(if (type == FeedType.LOCAL_LEAVE) selfID else chat.userId)
                val kicked = feed.kicked || type == FeedType.OPENLINK_KICKED || type == FeedType.CHANNEL_KICKED
                out += KakaoEvent.MemberLeft(chat, room, member(target, room), kicked)
            }
            FeedType.OPEN_MANAGER_GRANT, FeedType.OPEN_MANAGER_REVOKE -> {
                val targets = membersOf(feed.members + listOfNotNull(feed.member))
                val change = if (type == FeedType.OPEN_MANAGER_GRANT)
                    KakaoEvent.RoleChange.MANAGER_GRANTED
                else
                    KakaoEvent.RoleChange.MANAGER_REVOKED
                if (targets.isNotEmpty())
                    out += KakaoEvent.MemberRoleChanged(chat, room, change, targets, previousHost = null)
            }
            FeedType.OPENLINK_HAND_OVER_HOST -> {
                val newHost = feed.newHost ?: feed.member ?: feed.members.firstOrNull()
                out += KakaoEvent.MemberRoleChanged(
                    chat, room, KakaoEvent.RoleChange.HOST_CHANGED,
                    members = listOfNotNull(newHost).map { member(it, room) },
                    previousHost = feed.prevHost?.let { member(it, room) },
                )
            }
            null -> reportUnknownFeed(chat, room, feed)
            else -> {}
        }
    }

    /**
     * Reports [edit] to [out] once the edited message's row is at the edit's revision, or when there is no waiting for
     * that: the message isn't in the database, the feed names no revision, the edit has waited
     * [DecoderOptions.editWaitMillis], or it may not wait at all ([mayWait]). False while it waits.
     */
    private fun settleEdit(edit: PendingEdit, out: MutableList<KakaoEvent>, mayWait: Boolean = true): Boolean {
        val target = chatByLogId(edit.chat.chatId, edit.logId)
        val behind = target != null && edit.revision != null && target.v.modifyRevision < edit.revision
        // Due also when the clock went back.
        val waited = System.currentTimeMillis() - edit.since !in 0 until options.editWaitMillis
        if (behind && mayWait && !waited)
            return false
        if (behind)
            logger.warn {
                "Message ${edit.logId} in ${edit.room.name} was edited to revision ${edit.revision}, but KakaoTalk still " +
                    "has revision ${target?.v?.modifyRevision} of it: reporting the edit with the message as it is."
            }
        out += KakaoEvent.MessageModified(edit.chat, edit.room, edit.logId, target, edit.revision)
        return true
    }

    /**
     * Tells, once for each type, about a feed of a type this doesn't know: it only comes as [KakaoEvent.Feed], so
     * the event it should have been, if any, silently doesn't come.
     */
    private fun reportUnknownFeed(chat: ChatData, room: RoomData, feed: FeedData) {
        if (!reportedFeedTypes.add(feed.feedTypeInt))
            return
        logger.warn {
            "Unknown feed type ${feed.feedTypeInt} in ${room.name}: it is only reported as a feed (onKakaoFeed), " +
                "with no event of its own. If it should have one, please report it with this feed: ${chat.message}"
        }
    }

    private fun member(member: FeedData.FeedMember, room: RoomData): KakaoEvent.Member {
        val nickName = member.nickName?.takeIf(String::isNotBlank)
        val user = resolveUserOrNull(member.userId, room)
            ?: UnknownUserData(member.userId, nickName ?: "Unknown(${member.userId})")
        return KakaoEvent.Member(member.userId, nickName, user)
    }

    // ================================================================ chats

    private fun currentMaxPk(): Long =
        if (!chatLogs.available) 0L
        else session.queryFirst("SELECT MAX(_id) FROM ${chatLogs.from}") { it.long(0) } ?: 0L

    private fun chats(roomId: Long, beforePk: Long, limit: Int): List<ChatData> {
        if (!chatLogs.available)
            return emptyList()
        val chats = session.query(
            chatLogs.select("chat_id = ? AND _id < ?", "ORDER BY _id DESC LIMIT ?"),
            roomId, beforePk, limit.coerceIn(1, 1000),
        ) { it.toChatData() }.asReversed()

        val room = room(roomId)
        prefetchFriends(chats.map(ChatData::userId))
        for (chat in chats)
            chat.user = resolveUser(chat.userId, room)
        return chats
    }

    private fun chatByLogId(roomId: Long, logId: Long): ChatData? {
        if (!chatLogs.available)
            return null
        val chat = session.queryFirst(chatLogs.select("chat_id = ? AND id = ?", "LIMIT 1"), roomId, logId) { it.toChatData() }
            ?: return null
        chat.user = resolveUser(chat.userId, room(roomId))
        return chat
    }

    private fun readState(roomId: Long): ReadState? {
        if (!chatRooms.has("watermarks") || !chatRooms.has("active_member_ids"))
            return null
        return session.queryFirst(
            "SELECT active_member_ids, watermarks FROM ${chatRooms.from} WHERE id = ? LIMIT 1",
            roomId,
        ) { row -> ReadState(parseIdList(row.string("active_member_ids")), parseIdList(row.string("watermarks"))) }
    }

    // ================================================================ users

    private fun resolveUser(userId: Long, room: RoomData?): UserData =
        resolveUserOrNull(userId, room) ?: UnknownUserData(userId)

    private fun resolveUserOrNull(userId: Long, room: RoomData?): UserData? {
        if (userId == selfID)
            return selfUser
        // In open chats, the room's open profile comes first.
        if (room != null && room.isOpenChat)
            openMember(room, userId)?.let { return it }
        return friend(userId)
    }

    /**
     * The user KakaoTalk keeps a profile of. Where that is depends on the KakaoTalk version (see [FriendSource]):
     * crypto_user_database comes first where it is read, db2.friends after it for what it doesn't have.
     */
    private fun friend(userId: Long): NormalUserData? {
        if (cache.hasFriend(userId))
            return cache.cachedFriend(userId)
        val lookup = lookUpFriends(listOf(userId))
        val user = lookup.found[userId]
        // "No such user" isn't cached when crypto_user_database couldn't be read: the next lookup tries again.
        if (user != null || lookup.complete)
            cache.putFriend(userId, user)
        return user
    }

    /** Reads friends missing from the cache with one IN query per table, instead of one query per user. */
    private fun prefetchFriends(userIds: Collection<Long>) {
        val missing = userIds.asSequence()
            .distinct()
            .filter { it != selfID && !cache.hasFriend(it) }
            .toList()
        if (missing.isEmpty())
            return
        val lookup = lookUpFriends(missing)
        for (id in missing) {
            val user = lookup.found[id]
            if (user != null || lookup.complete)
                cache.putFriend(id, user)
        }
    }

    /**
     * The users of [ids] KakaoTalk keeps a profile of, by ID. Not [FriendLookup.complete] when
     * crypto_user_database should have been read and couldn't: the ones missing then may only be missing here.
     */
    private fun lookUpFriends(ids: List<Long>): FriendLookup {
        val found = HashMap<Long, NormalUserData>()
        var complete = true
        if (friendSource != FriendSource.Db2) {
            val inUserDb = fromUserDb { userDb, tables -> userDbFriends(userDb, tables, ids) }
            if (inUserDb == null)
                complete = false
            else
                found += inUserDb
        }
        if (friends.available) {
            for (chunk in ids.filter { it !in found }.chunked(500)) {
                session.query(friends.select("id IN (${placeholders(chunk.size)})"), *chunk.toTypedArray()) { it.toFriend(selfID) }
                    .filterNotNull()
                    .associateByTo(found, NormalUserData::id)
            }
        }
        return FriendLookup(found, complete)
    }

    private class FriendLookup(val found: Map<Long, NormalUserData>, val complete: Boolean)

    private fun allFriends(): List<NormalUserData> {
        if (cache.allFriendsLoaded)
            return cache.cachedFriends()
        // Both tables also hold people who aren't friends (met in a chat...), and the user's own row.
        val all = ArrayList<NormalUserData>()
        if (friendSource != FriendSource.Db2)
            all += fromUserDb { userDb, tables ->
                userDb.query(tables[KakaoTable.USER].select()) { it.toUserDbFriend() }.filterNotNull()
            } ?: return emptyList()
        if (friends.available) {
            val known = all.mapTo(HashSet()) { it.id }
            session.query(friends.select()) { it.toFriend(selfID) }
                .filterNotNull()
                .filterTo(all) { it.id !in known }
        }
        val list = all.filter { it.isFriend && it.id != selfID }
        cache.putAllFriends(list)
        return list
    }

    // ================================================================ crypto_user_database

    /**
     * Opens crypto_user_database where KakaoTalk has one (see [FriendSource]). db2.friends alone holds everyone when
     * there is none; without db2.friends, a failure costs the friends' names (they show as unknown users) and is
     * retried after [USER_DB_RETRY_MILLIS].
     */
    private fun openUserDatabase() {
        closeUserDatabase()
        val userDb = try {
            sessionFactory.openUserDatabase(options.baseDBPath)
        } catch (e: NoSuchDatabaseException) {
            if (friends.available) {
                friendSource = FriendSource.Db2
                return
            }
            return userDatabaseFailed("Couldn't open ${DecoderOptions.USER_DB}", e)
        } catch (e: Exception) {
            return userDatabaseFailed("Couldn't open ${DecoderOptions.USER_DB}", e)
        }
        if (userDb == null) {
            // This process reads the files itself then, so it can tell whether there is one.
            if (friends.available && !File(options.baseDBPath, DecoderOptions.USER_DB).exists()) {
                friendSource = FriendSource.Db2
                return
            }
            friendSource = FriendSource.UserDatabaseUnsupported
            logger.warn { "Friends are in ${DecoderOptions.USER_DB}, which can't be read here: they show as unknown users" }
            return
        }
        val tables = try {
            KakaoSchema.resolve(userDb, logger, KakaoDatabase.USER)
        } catch (e: Exception) {
            runCatching { userDb.close() }
            return userDatabaseFailed("Couldn't read the schema of ${DecoderOptions.USER_DB}", e)
        }
        val users = tables[KakaoTable.USER]
        if (!users.available) {
            runCatching { userDb.close() }
            if (friends.available) {
                friendSource = FriendSource.Db2
                return
            }
            return userDatabaseFailed("${KakaoTable.USER.label} doesn't exist", null)
        }
        mUserSession = userDb
        userSchema = tables
        lastUserDbVersion = -1L
        friendSource = FriendSource.UserDatabase
        // Names may have changed while it couldn't be read.
        cache.invalidateFriends()
        logger.info {
            val channels = when {
                tables[KakaoTable.TALK_CHANNEL].available -> KakaoTable.TALK_CHANNEL.label
                friends.available -> KakaoTable.FRIENDS.label
                else -> "nowhere"
            }
            "Friends are read from ${KakaoTable.USER.label}, Kakao channels from $channels"
        }
    }

    private fun userDatabaseFailed(message: String, error: Exception?) {
        val reason = if (error == null) message else "$message: ${error.message ?: error}"
        friendSource = FriendSource.UserDatabaseFailed(reason)
        userDbRetryAt = System.currentTimeMillis() + USER_DB_RETRY_MILLIS
        logger.warn(error) { reason }
    }

    private fun closeUserDatabase() {
        runCatching { mUserSession?.close() }
        mUserSession = null
        userSchema = null
    }

    /**
     * What [block] reads from crypto_user_database, or null when it can't be read. Its errors don't propagate (they
     * would make [db] reconnect the main session): they close it, to be opened again after [USER_DB_RETRY_MILLIS].
     */
    private inline fun <T : Any> fromUserDb(block: (ISqliteSession, KakaoSchema) -> T): T? {
        if (mUserSession == null && friendSource is FriendSource.UserDatabaseFailed
            && System.currentTimeMillis() >= userDbRetryAt) {
            logger.info { "Opening ${DecoderOptions.USER_DB} again" }
            openUserDatabase()
        }
        val userDb = mUserSession ?: return null
        val tables = userSchema ?: return null
        return try {
            block(userDb, tables)
        } catch (e: SessionException) {
            closeUserDatabase()
            userDatabaseFailed("Reading ${DecoderOptions.USER_DB} failed", e)
            null
        }
    }

    /** The users of [ids] crypto_user_database has, by ID: people, and the Kakao channels KakaoTalk 26.4 moved there. */
    private fun userDbFriends(userDb: ISqliteSession, tables: KakaoSchema, ids: List<Long>): Map<Long, NormalUserData> {
        val users = tables[KakaoTable.USER]
        val channels = tables[KakaoTable.TALK_CHANNEL]
        val found = HashMap<Long, NormalUserData>()
        for (chunk in ids.chunked(500)) {
            userDb.query(users.select("id IN (${placeholders(chunk.size)})"), *chunk.toTypedArray()) { it.toUserDbFriend() }
                .filterNotNull()
                .associateByTo(found, NormalUserData::id)
            val rest = chunk.filter { it !in found }
            if (rest.isNotEmpty() && channels.available)
                userDb.query(channels.select("id IN (${placeholders(rest.size)})"), *rest.toTypedArray()) { it.toTalkChannelUser() }
                    .filterNotNull()
                    .associateByTo(found, NormalUserData::id)
        }
        return found
    }

    /** crypto_user_database changes when friends do; their names also make rooms' names. */
    private fun checkUserDatabase() {
        val version = fromUserDb { userDb, _ -> userDb.dataVersion("main") } ?: return
        if (version != lastUserDbVersion) {
            if (lastUserDbVersion != -1L) {
                logger.debug { "${DecoderOptions.USER_DB} changed ($lastUserDbVersion -> $version), invalidating friends" }
                cache.invalidateFriends()
            }
            lastUserDbVersion = version
        }
    }

    private fun placeholders(count: Int): String =
        List(count) { "?" }.joinToString(", ")


    /** The room's open link, when members can be looked up by it (see [KakaoTable.OPEN_CHAT_MEMBER]). */
    private fun memberLinkOf(room: RoomData): Long? =
        room.linkId?.takeIf { it > 0 && openMembers.has("link_id") }

    /**
     * [userId]'s profile in the open chat [room]. Newer KakaoTalk versions key open_chat_member by (user_id, link_id)
     * and leave involved_chat_id 0 for most members, so the link comes first; involved_chat_id is what older versions
     * have (and what a row of a room without a link names).
     */
    private fun openMember(room: RoomData, userId: Long): OpenChatMemberData? {
        if (!openMembers.available)
            return null
        return cache.openMember(room.id, userId) {
            val linkId = memberLinkOf(room)
            val byLink = linkId?.let {
                session.queryFirst(openMembers.select("user_id = ? AND link_id = ?", "LIMIT 1"), userId, it) { row -> row.toOpenChatMember(selfID) }
            }
            when {
                byLink != null                      -> byLink
                openMembers.has("involved_chat_id") ->
                    session.queryFirst(openMembers.select("user_id = ? AND involved_chat_id = ?", "LIMIT 1"), userId, room.id) { it.toOpenChatMember(selfID) }
                linkId == null                      ->
                    session.queryFirst(openMembers.select("user_id = ?", "LIMIT 1"), userId) { it.toOpenChatMember(selfID) }
                else                                -> null
            }
        }
    }

    /** Every open_chat_member row of [room] (by link when possible, see [openMember]), into the cache too. */
    private fun openMembersOf(room: RoomData): List<OpenChatMemberData> {
        val linkId = memberLinkOf(room)
        val rows = when {
            linkId != null                      -> session.query(openMembers.select("link_id = ?"), linkId) { it.toOpenChatMember(selfID) }
            openMembers.has("involved_chat_id") -> session.query(openMembers.select("involved_chat_id = ?"), room.id) { it.toOpenChatMember(selfID) }
            else                                -> emptyList()
        }.filterNotNull()
        for (member in rows)
            cache.putOpenMember(room.id, member.id, member)
        return rows
    }

    private fun members(roomId: Long): List<UserData> {
        val room = room(roomId) ?: return emptyList()
        if (room.isOpenChat && openMembers.available) {
            // Who is in the room now. A link's rows also hold members who left, and 1:1 open chats share their link.
            val ids = room.activeMemberIds.ifEmpty { room.members }.distinct().filter { it != selfID }
            val rows = openMembersOf(room)
            if (ids.isEmpty())
                return listOf(selfUser) + rows.filter { it.chatId == room.id && it.id != selfID }
            val profiles = rows.associateBy(OpenChatMemberData::id)
            prefetchFriends(ids.filter { it !in profiles })
            return listOf(selfUser) + ids.map { id -> profiles[id] ?: friend(id) ?: UnknownUserData(id) }
        }
        val ids = (room.members + room.activeMemberIds).distinct().filter { it != selfID }
        prefetchFriends(ids)
        return listOf(selfUser) + ids.map { resolveUser(it, room) }
    }

    private fun resolveSelf(): Pair<Long, String> {
        val profile = if (openProfiles.available)
            session.queryFirst(openProfiles.select(suffix = "LIMIT 1")) { row ->
                val enc = row.int("enc") ?: 0
                val userId = row.long("user_id")
                val nickname = row.string("nickname")?.let { KakaoCrypto.decryptOrRaw(userId ?: 0L, enc, it) }
                userId to nickname
            }
        else null

        // The user_id of a message the user sent is the surest source.
        val fromLogs = if (options.selfId == null && chatLogs.available && chatLogs.has("v"))
            session.queryFirst(
                "SELECT user_id FROM ${chatLogs.from} WHERE v LIKE ? ORDER BY _id DESC LIMIT 1",
                "%\"isMine\":true%",
            ) { it.long("user_id") }
        else null

        val id = options.selfId ?: fromLogs ?: profile?.first ?: -1L
        val name = options.selfName ?: profile?.second ?: ""
        if (id == -1L)
            logger.warn { "Failed to resolve the user's own id. Set it in the plugin settings." }
        return id to name
    }

    // ================================================================ rooms

    /** The room [roomId], from the cache unless [fresh] asks for its row as it is now. */
    private fun room(roomId: Long, fresh: Boolean = false): RoomData? {
        if (!fresh)
            cache.room(roomId)?.let { return it }
        if (!chatRooms.available)
            return null
        val raw = session.queryFirst(chatRooms.select("id = ?", "LIMIT 1"), roomId, mapper = ::RawRoom)
        if (raw == null) {
            cache.invalidateRoom(roomId)
            return null
        }
        return buildRoom(raw)
    }

    private fun allRooms(): List<RoomData> {
        if (!chatRooms.available)
            return emptyList()
        val order = if (chatRooms.has("last_updated_at")) "ORDER BY last_updated_at DESC" else "ORDER BY _id DESC"
        val raws = session.query(chatRooms.select(suffix = order), mapper = ::RawRoom)
        allFriends() // Loads the friends that room names are made of, at once.
        // From the rows just read, not the cache: its rooms may hold counts and read marks from minutes ago.
        return raws.map(::buildRoom)
    }

    private fun openLink(linkId: Long): OpenLinkData? {
        if (!openLinks.available)
            return null
        return cache.openLink(linkId) { id ->
            session.queryFirst(openLinks.select("id = ?", "LIMIT 1"), id) { it.toOpenLink() }
        }
    }

    private fun allOpenLinks(): List<OpenLinkData> =
        if (!openLinks.available) emptyList()
        else session.query(openLinks.select()) { it.toOpenLink() }.filterNotNull()

    /** The room of [raw], which also goes into the cache, with what it was built from (see [DataCache.putRoom]). */
    private fun buildRoom(raw: RawRoom): RoomData {
        val type = RoomData.Type.of(raw.type)
        val customName = raw.privateMeta.stringField("name")
        val meta = parseRoomMeta(raw.meta)
        val linkId = raw.linkId?.takeIf { it > 0 }
        val openLink = linkId?.let(::openLink)
        val isOpen = type == RoomData.Type.OM || type == RoomData.Type.OD

        val namedByUser = customName ?: meta.title
        // Only then are friends looked up for the name.
        val usesFriends = !isOpen && namedByUser == null
        val name = when {
            isOpen      -> openLink?.name ?: namedByUser
            usesFriends -> generateRoomName(raw.members)
            else        -> namedByUser
        }

        return RoomData(
            id                 = raw.id,
            type               = type,
            name               = name ?: "Unknown(${raw.id})",
            customName         = customName,
            title              = meta.title,
            notice             = meta.notice,
            members            = raw.members,
            activeMemberIds    = raw.activeMemberIds,
            activeMembersCount = raw.activeMembersCount,
            watermarks         = raw.watermarks,
            lastLogId          = raw.lastLogId,
            lastReadLogId      = raw.lastReadLogId,
            lastUpdatedAt      = raw.lastUpdatedAt,
            unreadCount        = raw.unreadCount,
            muteUntilAt        = raw.muteUntilAt,
            linkId             = raw.linkId,
            openLink           = openLink,
            moimMeta           = raw.moimMeta,
            privateMeta        = raw.privateMeta,
            meta               = raw.meta,
            v                  = raw.v,
        ).also { cache.putRoom(it, usesLink = linkId != null, usesFriends = usesFriends) }
    }

    /** Names the room after the other members, as KakaoTalk does. For a 1:1 chat, the other person's name. */
    private fun generateRoomName(members: List<Long>): String? {
        val others = members.filter { it != selfID }
        if (others.isEmpty())
            return selfName.takeIf(String::isNotEmpty)
        prefetchFriends(others.take(MAX_NAMES_IN_ROOM_NAME))
        val names = others.take(MAX_NAMES_IN_ROOM_NAME).mapNotNull { friend(it)?.name }
        if (names.isEmpty())
            return null
        val rest = others.size - names.size
        return names.joinToString(", ") + if (rest > 0) " 외 ${rest}명" else ""
    }

    private fun fallbackRoom(roomId: Long): RoomData =
        RoomData(id = roomId, type = RoomData.Type.Unknown, name = "Unknown($roomId)")

    /** The values of one chat_rooms row, so that no other query runs while its cursor is open. */
    private class RawRoom(row: Row) {
        val id                 = row.long("id") ?: 0L
        val type               = row.string("type")
        val members            = parseIdList(row.string("members"))
        val activeMemberIds    = parseIdList(row.string("active_member_ids"))
        val activeMembersCount = row.int("active_members_count")
        val watermarks         = parseIdList(row.string("watermarks"))
        val lastLogId          = row.long("last_log_id")
        val lastReadLogId      = row.long("last_read_log_id")
        val lastUpdatedAt      = row.long("last_updated_at")
        val unreadCount        = row.int("unread_count")
        val muteUntilAt        = row.long("mute_until_at")
        val linkId             = row.long("link_id")
        val moimMeta           = row.string("moim_meta")
        val privateMeta: JsonElement? = row.string("private_meta")?.let(::parseJsonOrNull)
        val meta       : JsonElement? = row.string("meta")?.let(::parseJsonOrNull)
        val v          : JsonElement? = row.string("v")?.let(::parseJsonOrNull)
    }

    // ================================================================ connection

    private fun openSession() {
        // Whether the files exist is the factory's to check (see SessionFactory.requiringFiles): this process may not
        // be able to see them at all, when a root helper opens them.
        val session = sessionFactory.open(mainDBFile.absolutePath, subDBFile.absolutePath)
        try {
            schema = KakaoSchema.resolve(session, logger)
        } catch (e: Exception) {
            runCatching { session.close() }
            throw e
        }
        mSession = session
        lastMainVersion = -1L
        lastDb2Version = -1L
        openUserDatabase()
        // db2.friends isn't missing when crypto_user_database took its place.
        missingTables = schema.missingTables
            .filterNot { it == KakaoTable.FRIENDS && friendSource == FriendSource.UserDatabase }
            .map(KakaoTable::label)
    }

    /**
     * Opens a new session in place of the current one. On failure the connection is [DecoderHealth.Lost] (until an
     * attempt succeeds, see [reopenIfDue]) and this throws a [SessionException].
     */
    private fun reconnect() {
        logger.warn { "Reconnecting to the database..." }
        runCatching { mSession?.close() }
        mSession = null
        closeUserDatabase()
        try {
            openSession()
        } catch (e: Exception) {
            connectionLost(e)
            throw e as? SessionException ?: SessionException(e.message ?: e.toString(), e)
        }
        cache.invalidateAll()
        if (mHealth.value is DecoderHealth.Lost)
            logger.info { "Reconnected to the database" }
        reconnectFailures = 0
        mHealth.value = DecoderHealth.Ok
    }

    private fun connectionLost(error: Exception) {
        val now = System.currentTimeMillis()
        val delay = (options.reconnectDelayMillis shl reconnectFailures.coerceAtMost(MAX_BACKOFF_DOUBLINGS))
            .coerceAtMost(options.maxReconnectDelayMillis)
        reconnectFailures++
        val reason = error.message ?: error.toString()
        val since = (mHealth.value as? DecoderHealth.Lost)?.since ?: now
        mHealth.value = DecoderHealth.Lost(reason, since, retryAt = now + delay)
        logger.error(error) { "Couldn't reopen the database ($reason); trying again in ${(delay + 999) / 1000}s" }
    }

    /** After a failed [reconnect], tries again once the wait is over; until then, fails at once. */
    private fun reopenIfDue() {
        val lost = mHealth.value as? DecoderHealth.Lost
        if (lost != null && System.currentTimeMillis() < lost.retryAt)
            throw SessionException("The database connection is lost: ${lost.reason}")
        reconnect()
    }

    /**
     * Runs [block] on the database thread. On a [SessionException], reconnects once and retries. When the connection
     * couldn't be reopened before, reopens it first, if the next attempt is due; otherwise fails at once.
     */
    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) {
            check(!closed) { "Decoder is closed" }
            if (mSession == null)
                reopenIfDue()
            try {
                block()
            } catch (e: SessionException) {
                logger.warn(e) { "Database error, retrying after reconnect: ${e.message}" }
                reconnect()
                block()
            }
        }

    /** [db], for what reads the cache: polls only refresh it when there are new rows (see [refreshCaches]). */
    private suspend fun <T> cachedDb(block: () -> T): T =
        db {
            refreshCaches()
            block()
        }

    private companion object {
        /** The most edits that wait for their message to be rewritten; past it, an edit is reported as the row is. */
        const val MAX_PENDING_EDITS = 64

        const val MAX_NAMES_IN_ROOM_NAME = 4

        /** reconnectDelayMillis doubles at most this many times (the max delay usually caps it first). */
        const val MAX_BACKOFF_DOUBLINGS = 10

        const val RECONNECT_TICK_MARGIN_MILLIS = 50L

        /** How long after a failure crypto_user_database is opened again. */
        const val USER_DB_RETRY_MILLIS = 5 * 60_000L
    }
}

/** Whether the decoder's connection works. */
sealed class DecoderHealth {

    data object Ok : DecoderHealth()

    /**
     * The connection broke and reopening it failed, at [since]: nothing is read until it is reopened, which is tried
     * again at [retryAt] (and later, waiting longer each time). Rows added meanwhile are read once it is.
     */
    data class Lost(val reason: String, val since: Long, val retryAt: Long) : DecoderHealth()
}

/**
 * Where the decoder reads the friend list from. KakaoTalk moved it in two steps:
 * - until 25.3, db2.friends holds everyone: people and Kakao channels;
 * - from 25.4 to 26.3, people are in crypto_user_database.user and db2.friends keeps the channels only;
 * - from 26.4, channels are in crypto_user_database.talk_channel and db2.friends is gone.
 */
sealed class FriendSource {

    /** KakaoTalk2.db's friends table alone: there is no crypto_user_database (KakaoTalk until 25.3). */
    data object Db2 : FriendSource()

    /** crypto_user_database (KakaoTalk 25.4 and later), and db2.friends for the Kakao channels while it is there. */
    data object UserDatabase : FriendSource()

    /** The friend list is in crypto_user_database, which the session factory can't read (only root mode does). */
    data object UserDatabaseUnsupported : FriendSource()

    /** crypto_user_database couldn't be opened or read; it is tried again every so often. */
    data class UserDatabaseFailed(val reason: String) : FriendSource()
}

/**
 * How far each active member of a room has read. [watermarks] holds the last read log id of each of [memberIds],
 * in the same order.
 */
data class ReadState(
    val memberIds: List<Long>,
    val watermarks: List<Long>,
) {
    /** Members who haven't read up to [logId] yet. Approximate: it is what the watermarks say right now. */
    fun unreadCount(logId: Long): Int =
        watermarks.count { it < logId }
}
