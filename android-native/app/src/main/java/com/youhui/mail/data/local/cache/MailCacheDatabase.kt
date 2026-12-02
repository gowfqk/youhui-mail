package com.youhui.mail.data.local.cache

import android.content.Context
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 离线缓存实体：
 * - CachedMailItem：完整列表 DTO；viewFolder 是逻辑视图，folder 是实际邮箱路径。
 * - CachedMessageDetail：详情 JSON 原文（kotlinx 序列化），带缓存时间做淘汰。
 * 读/星标列是本地操作的权威值，读取 payload 时覆盖其中的旧标记。
 */
@Entity(tableName = "cached_mail_items")
data class CachedMailItem(
    @PrimaryKey val rowKey: String,          // viewFolder + accountId + actual folder + uid
    val accountId: String,
    val uid: Long,
    val folder: String,
    val viewFolder: String,
    val payload: String,
    val sortKey: Long,                        // dateEpoch；uid 仅用于同日期排序
    val dateEpoch: Long,
    val subject: String,
    val fromNames: String,                    // 展示用：首地址 name/email
    val unread: Boolean,
    val flagged: Boolean,
    val cachedAt: Long
)

@Entity(tableName = "cached_message_details")
data class CachedMessageDetail(
    @PrimaryKey val rowKey: String,            // accountId|folder|uid
    val accountId: String,
    val uid: Long,
    val folder: String,
    val payload: String,                       // MessageDto JSON（attachments=meta 形态）
    val cachedAt: Long
)

@Database(
    entities = [CachedMailItem::class, CachedMessageDetail::class],
    version = 2,
    exportSchema = false
)
abstract class MailCacheDatabase : RoomDatabase() {
    abstract fun dao(): MailCacheDao

    companion object {
        @Volatile
        private var instance: MailCacheDatabase? = null

        // v1 rows lost DTO metadata and actual mailbox paths; only invalidate LIST rows.
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS cached_mail_items")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS cached_mail_items (
                        rowKey TEXT NOT NULL PRIMARY KEY,
                        accountId TEXT NOT NULL,
                        uid INTEGER NOT NULL,
                        folder TEXT NOT NULL,
                        viewFolder TEXT NOT NULL,
                        payload TEXT NOT NULL,
                        sortKey INTEGER NOT NULL,
                        dateEpoch INTEGER NOT NULL,
                        subject TEXT NOT NULL,
                        fromNames TEXT NOT NULL,
                        unread INTEGER NOT NULL,
                        flagged INTEGER NOT NULL,
                        cachedAt INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        fun get(context: Context): MailCacheDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, MailCacheDatabase::class.java, "youhui_mail_cache.db")
                .addMigrations(MIGRATION_1_2)
                .build()
                .also { instance = it }
        }
    }
}
