package dev.mooner.kakaodb.core.parser

import dev.mooner.kakaodb.core.model.ChatType
import dev.mooner.kakaodb.core.crypto.KakaoCrypto
import dev.mooner.kakaodb.core.model.FeedType
import dev.mooner.kakaodb.core.model.MessageVersion
import dev.mooner.kakaodb.core.sqlite.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KakaoParserTest {

    private class MapRow(private val values: Map<String, Any?>) : Row {
        override fun has(column: String) = column in values
        override fun value(column: String) = values[column]
        override fun value(index: Int) = values.values.toList()[index]
    }

    private fun chat(type: Int, message: String = "", attachment: String? = null, extra: Map<String, Any?> = emptyMap()) =
        MapRow(mapOf(
            "_id" to 1L, "id" to 100L, "type" to type, "chat_id" to 5L, "user_id" to 7L,
            "message" to message, "attachment" to attachment, "created_at" to 1700000000L, "v" to """{"enc":0}""",
        ) + extra).toChatData()

    @Test
    fun readsThreadColumns() {
        // A thread message as KakaoTalk stores it: a plain TEXT row, the answered message only in thread_id.
        val inThread = chat(1, "답글", extra = mapOf("thread_id" to 3963860340598970370L, "scope" to 3L))
        assertEquals(3963860340598970370L, inThread.threadId)
        assertEquals(3, inThread.scope)
        assertTrue(inThread.isThreadMessage)
        assertNull(inThread.reply)

        val inRoom = chat(1, "일반", extra = mapOf("thread_id" to null, "scope" to 1L))
        assertNull(inRoom.threadId)
        assertEquals(1, inRoom.scope)
        assertFalse(inRoom.isThreadMessage)

        assertNull(chat(1, extra = mapOf("thread_id" to 0L)).threadId)
        // The message a thread hangs from, should it point at itself, isn't in the thread.
        assertFalse(chat(1, extra = mapOf("thread_id" to 100L)).isThreadMessage)

        // KakaoTalk versions without threads.
        val old = chat(1, "옛 버전")
        assertNull(old.threadId)
        assertNull(old.scope)
        assertFalse(old.isThreadMessage)
    }

    @Test
    fun keepsBothReplyAndThreadOfAReplyInAThread() {
        val chat = chat(26, "답장", """{"src_logId":3963860387064014849,"src_userId":6745167440951600721,"src_linkId":430278541,"src_type":1}""",
            extra = mapOf("thread_id" to 3963860340598970370L, "scope" to 3L))
        assertEquals(3963860387064014849L, chat.reply?.logId)
        assertEquals(6745167440951600721L, chat.reply?.userId)
        assertEquals(3963860340598970370L, chat.threadId)
    }

    @Test
    fun parsesMentionsWithNumberOrStringIds() {
        val chat = chat(1, "@철수 @영희 안녕", """{"mentions":[{"user_id":123,"at":[1],"len":2},{"user_id":"18000000000000030","at":[2,3],"len":2}]}""")
        assertEquals(listOf(123L, 18000000000000030L), chat.mentions.map { it.userId })
        assertEquals(listOf(2, 3), chat.mentions[1].positions)
    }

    @Test
    fun parsesReplies() {
        val chat = chat(26, "답장", """{"attach_only":false,"src_logId":"3000000000000000001","src_userId":42,"src_message":"원본","src_type":1,"mentions":[]}""")
        assertEquals(ChatType.REPLY, chat.type)
        val reply = chat.reply!!
        assertEquals(3000000000000000001L, reply.logId)
        assertEquals(42L, reply.userId)
        assertEquals("원본", reply.message)
    }

    @Test
    fun parsesMedia() {
        val photo = chat(2, "사진", """{"url":"https://p/1.jpg","w":640,"h":480,"thumbnailUrl":"https://p/t.jpg","s":1234,"mt":"image/jpeg"}""")
        assertEquals("https://p/1.jpg", photo.media.single().url)
        assertEquals(640, photo.media.single().width)

        val multi = chat(27, "사진 2장", """{"imageUrls":["https://p/a","https://p/b"],"thumbnailUrls":["t1","t2"],"wl":[1,2],"hl":[3,4],"sl":[5,6],"mtl":["image/png","image/jpeg"]}""")
        assertEquals(listOf("https://p/a", "https://p/b"), multi.media.map { it.url })
        assertEquals(listOf(3, 4), multi.media.map { it.height })

        val file = chat(18, "파일", """{"name":"a.pdf","url":"https://f/a.pdf","size":99,"expire":1700100000}""")
        assertEquals("a.pdf", file.media.single().name)
        assertEquals(1700100000L, file.media.single().expiresAt)

        val map = chat(16, "지도", """{"lat":"37.5","lng":127.0,"a":"서울","t":"광화문"}""")
        assertEquals(37.5, map.location!!.latitude, 0.0)
        assertEquals("광화문", map.location?.title)
    }

    @Test
    fun parsesFeedsAndKeepsUnknownFields() {
        val feed = chat(0, """{"feedType":15,"prevHost":{"userId":1,"nickName":"A"},"newHost":{"userId":2,"nickName":"B"},"extra":1}""").feed!!
        assertEquals(FeedType.OPENLINK_HAND_OVER_HOST, feed.feedType)
        assertEquals(2L, feed.newHost!!.userId)
        assertTrue("extra" in feed.raw!!)

        val hidden = chat(0, """{"feedType":13,"logIds":[11,12],"logId":12,"hidden":true}""").feed!!
        assertEquals(listOf(11L, 12L), hidden.targetLogIds)
    }

    @Test
    fun parsesCoverFeeds() {
        // As KakaoTalk records "가리기" since feed type 26 took over from 13.
        val feed = chat(0, """{"feedType":26,"coverType":"openchat_blind","hidden":false,"chatLogInfos":[{"logId":3141592653589793238,"type":1},{"logId":"12","type":2}],"logId":456}""").feed!!
        assertEquals(FeedType.MESSAGE_COVERED, feed.feedType)
        assertEquals("openchat_blind", feed.coverType)
        assertEquals(listOf(3141592653589793238L, 12L), feed.targetLogIds)
        assertEquals(listOf(1, 2), feed.chatLogInfos.map { it.type })
        assertEquals(456L, feed.logId)

        // Without chatLogInfos, logId is all there is.
        assertEquals(listOf(456L), chat(0, """{"feedType":26,"logId":456}""").feed!!.targetLogIds)
    }

    @Test
    fun keepsTypeAndJsonOfFeedsWithUnreadableFields() {
        val feed = chat(0, """{"feedType":2,"member":"retyped","extra":1}""").feed!!
        assertEquals(FeedType.LEAVE, feed.feedType)
        assertTrue(feed.fieldsUnreadable)
        assertNull(feed.member)
        assertTrue("extra" in feed.raw!!)

        assertNull(chat(0, "not json").feed)
    }

    @Test
    fun readsEditsOfAMessage() {
        // v of an edited message as KakaoTalk 26.9.1 stores it: modifyLog is text holding a JSON array.
        val first = KakaoCrypto.encrypt(7L, 31, "처음")
        val second = KakaoCrypto.encrypt(7L, 31, "둘째")
        val v = """{"enc":31,"origin":"MSG","modifyRevision":2,"modifyLog":"[{\"message\":\"$second\",\"revision\":1,\"enc\":31},{\"message\":\"$first\",\"revision\":0,\"enc\":31}]"}"""
        val edited = chat(1, KakaoCrypto.encrypt(7L, 31, "셋째"), extra = mapOf("v" to v))
        assertEquals("셋째", edited.message)
        assertTrue(edited.isModified)
        assertEquals(2, edited.v.modifyRevision)
        assertEquals(listOf(MessageVersion(0, "처음"), MessageVersion(1, "둘째")), edited.previousVersions)

        // Never edited, and KakaoTalk versions without edits.
        for (plain in listOf(chat(1, "그대로", extra = mapOf("v" to """{"enc":0,"modifyRevision":0}""")), chat(1, "그대로"))) {
            assertFalse(plain.isModified)
            assertTrue(plain.previousVersions.isEmpty())
        }
        // An edit whose earlier texts KakaoTalk didn't keep, or keeps in a way this can't read.
        for (log in listOf("", ""","modifyLog":"oops"""", ""","modifyLog":"[{\"revision\":0}]"""")) {
            val unknown = chat(1, "고침", extra = mapOf("v" to """{"enc":0,"modifyRevision":1$log}"""))
            assertTrue(unknown.isModified)
            assertTrue(unknown.previousVersions.isEmpty())
        }
    }

    @Test
    fun parsesEditFeeds() {
        val feed = chat(0, """{"feedType":25,"logId":3979883231127488513,"hidden":true,"targetRevision":1}""").feed!!
        assertEquals(FeedType.MODIFY_MESSAGE, feed.feedType)
        assertEquals(3979883231127488513L, feed.logId)
        assertEquals(1, feed.targetRevision)
    }

    @Test
    fun knowsKakaoTalksFeedTypes() {
        // KakaoTalk 26.10.2's numbers. The names are what scripts see: a rename breaks them.
        val known = mapOf(
            -1 to "LOCAL_LEAVE", 1 to "INVITE", 2 to "LEAVE", 3 to "SECRET_LEAVE", 4 to "OPENLINK_JOIN",
            5 to "OPENLINK_DELETE_LINK", 6 to "OPENLINK_KICKED", 7 to "CHANNEL_KICKED", 8 to "CHANNEL_DELETED",
            10 to "RICH_CONTENT", 11 to "OPEN_MANAGER_GRANT", 12 to "OPEN_MANAGER_REVOKE", 13 to "OPENLINK_REWRITE_FEED",
            14 to "DELETE_TO_ALL", 15 to "OPENLINK_HAND_OVER_HOST", 16 to "DRAWER_DELETED", 18 to "TEAM_CHANNEL_EVENT",
            19 to "OPENLINK_ILLEGAL_BLIND", 21 to "TIMECHAT_SAFE_BOT_BLIND", 22 to "OPENLINK_BLIND", 23 to "CHAT_BOT_EVENT",
            24 to "SET_MESSAGE_TTL", 25 to "MODIFY_MESSAGE", 26 to "MESSAGE_COVERED", 27 to "MANAGER_SPEAK_MODE",
            28 to "LINKIFY_GIFT_FEED", 29 to "NOTICE_FEED",
        )
        assertEquals(known, FeedType.entries.associate { it.typeInt to it.name })
    }

    @Test
    fun readsLargeVideosAndFilesAsMedia() {
        val video = chat(28, attachment = """{"url":"https://v/large.mp4","thumbnailUrl":"https://v/large.jpg","w":1920,"h":1080,"s":999999999,"d":600}""")
        assertEquals(ChatType.LARGE_VIDEO, video.type)
        assertEquals("video", video.media.single().kind)
        assertEquals(600, video.media.single().durationSeconds)

        val file = chat(29, attachment = """{"url":"https://f/large.zip","name":"large.zip","size":999999999,"expire":1800000000}""")
        assertEquals(ChatType.LARGE_FILE, file.type)
        assertEquals("file", file.media.single().kind)
        assertEquals("large.zip", file.media.single().name)
    }

    @Test
    fun readsFriendsOfBothDatabases() {
        // db2.friends: values encrypted for the user (id 1), account_id plain. `type` is what `relation` is below.
        fun enc(text: String) = KakaoCrypto.encrypt(1L, 31, text)
        fun friendRow(vararg more: Pair<String, Any?>) =
            MapRow(mapOf<String, Any?>("id" to 7L, "enc" to 31L, "name" to enc("이름")) + more).toFriend(1L)!!
        val friend = friendRow("nick_name" to enc("별명"), "account_id" to 77L, "type" to 2L, "member_type" to 1L, "user_type" to 0L)
        assertEquals("이름", friend.name)
        assertEquals("별명", friend.nickName)
        assertEquals(77L, friend.accountId)
        assertTrue(friend.isFriend)
        assertEquals(
            listOf(false, false, false, false, false, true, true, true, false, false),
            listOf(-10L, -4L, -3L, -2L, 0L, 1L, 2L, 3L, 9L, 1000L).map { friendRow("type" to it).isFriend },
        )
        // KakaoTalk 25.4 to 26.3 keeps member_type without its value: type decides.
        assertTrue(friendRow("type" to 1L, "member_type" to 0L).isFriend)
        assertFalse(friendRow("type" to 0L, "member_type" to 1L).isFriend)
        // A purged row becomes "unknown" when KakaoTalk moves it; Kakao channels are added, not befriended.
        assertFalse(friendRow("type" to 1L, "purged" to 1L).isFriend)
        assertFalse(friendRow("type" to 1L, "user_type" to 1L).isFriend)
        assertFalse(friendRow("type" to 1L, "user_type" to 2L).isFriend)
        // Without type, member_type; without both, the table was the friend list.
        assertTrue(friendRow("member_type" to 1L).isFriend)
        assertFalse(friendRow("member_type" to 0L).isFriend)
        assertTrue(friendRow().isFriend)

        // crypto_user_database.user: plain values; relation 1, 2 and 3 are friends.
        fun user(relation: Long?) = MapRow(mapOf(
            "id" to 7L, "nickname" to "이름", "friend_nickname" to "별명", "account_id" to 77L, "relation" to relation,
        ).filterValues { it != null }).toUserDbFriend()!!
        assertEquals("이름", user(1).name)
        assertEquals("별명", user(1).nickName)
        assertEquals(77L, user(1).accountId)
        assertEquals(listOf(false, false, true, true, true, false), listOf(-3L, 0L, 1L, 2L, 3L, 4L).map { user(it).isFriend })
        assertTrue(user(null).isFriend)
        assertNull(MapRow(mapOf("id" to 7L, "nickname" to "이름", "relation" to 1L)).toUserDbFriend()!!.nickName)

        val channel = MapRow(mapOf("id" to 6L, "name" to "채널", "original_profile_image_url" to "https://c/o.jpg")).toTalkChannelUser()!!
        assertEquals("https://c/o.jpg", channel.profileImageURL)
        assertFalse(channel.isFriend)
    }

    @Test
    fun ignoresDeletedFlagInType() {
        val chat = chat(0x4000 or 1, "지워진 메시지")
        assertTrue(chat.deleted)
        assertEquals(ChatType.TEXT, chat.type)
        assertNull(chat.feed)
    }
}
