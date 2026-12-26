package com.darius.listmanager.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.concurrent.atomic.AtomicLong

@Entity(
    tableName = "session_items",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = ProductEntity::class,
            parentColumns = ["id"],
            childColumns = ["productId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("sessionId"),
        Index("productId"),
        Index(value = ["sessionId", "productId"], unique = true)
    ]
)
data class SessionItemEntity(
    /** The server's id, or a negative [newLocalId] until the server has the row. */
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sessionId: Long,
    val productId: Long,
    val quantity: Int = 1,
    /** Server optimistic-lock version (GlobalSessionItem.version). Local-only rows keep 1. */
    val version: Int = 1,
) {
    companion object {
        private val lastLocalId = AtomicLong()

        /**
         * Negative, because the server hands out positive ids: a local id equal to another
         * row's server id would send later edits to the wrong product. Never reused, because
         * queued edits still name a row after it is gone. Later ids are further from zero.
         */
        fun newLocalId(): Long = -lastLocalId.updateAndGet { last ->
            maxOf(last + 1, System.currentTimeMillis() * 1000)
        }
    }
}
