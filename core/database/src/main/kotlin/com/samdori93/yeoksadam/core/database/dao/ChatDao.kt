package com.samdori93.yeoksadam.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.samdori93.yeoksadam.core.database.entity.ChatMessageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatDao {

    @Query("SELECT * FROM chat_messages WHERE figureId = :figureId ORDER BY timestamp ASC")
    fun getMessagesByFigureId(figureId: String): Flow<List<ChatMessageEntity>>

    @Insert
    suspend fun insertMessage(message: ChatMessageEntity)

    @Insert
    suspend fun insertAll(messages: List<ChatMessageEntity>)

    /** 모든 대화 (계정을 바꿀 때 보관용) */
    @Query("SELECT * FROM chat_messages ORDER BY timestamp ASC, id ASC")
    suspend fun all(): List<ChatMessageEntity>

    @Query("DELETE FROM chat_messages WHERE figureId = :figureId")
    suspend fun clearHistory(figureId: String)

    @Query("DELETE FROM chat_messages")
    suspend fun clearAll()

    /** 서버에 보낼 최근 대화 (최신 limit 개를 오래된 순으로) */
    @Query(
        "SELECT * FROM (SELECT * FROM chat_messages WHERE figureId = :figureId " +
            "ORDER BY timestamp DESC, id DESC LIMIT :limit) ORDER BY timestamp ASC, id ASC",
    )
    suspend fun recent(figureId: String, limit: Int): List<ChatMessageEntity>

    @Query("SELECT COUNT(DISTINCT figureId) FROM chat_messages")
    fun roomCount(): Flow<Int>

    /** 같은 말이 이미 있는지 (서버 기록을 되살릴 때 겹치지 않게) */
    @Query("SELECT COUNT(*) FROM chat_messages WHERE figureId = :figureId AND role = :role AND text = :text")
    suspend fun countSame(figureId: String, role: String, text: String): Int
}