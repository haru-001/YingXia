package com.ggaag.filmbox.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction

/** 观看记录和收藏存在 SQLite（Room）；设置类的小数据仍在 SharedPreferences */
@Database(entities = [HistoryItem::class, FavItem::class], version = 1, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun history(): HistoryDao
    abstract fun favs(): FavDao

    companion object {
        @Volatile private var inst: AppDb? = null
        fun get(ctx: Context): AppDb = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "filmbox.db")
                .allowMainThreadQueries()   // 只有启动时读一次（几百行）；写入都在后台线程
                .fallbackToDestructiveMigration()
                .build().also { inst = it }
        }
    }
}

@Dao
interface HistoryDao {
    @Query("SELECT * FROM history ORDER BY time DESC LIMIT 300") fun all(): List<HistoryItem>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(h: HistoryItem)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putAll(l: List<HistoryItem>)
    @Query("DELETE FROM history WHERE siteKey = :site AND vodId = :id") fun delete(site: String, id: String)
    @Query("DELETE FROM history") fun clear()
    @Query("DELETE FROM history WHERE time < (SELECT MIN(time) FROM (SELECT time FROM history ORDER BY time DESC LIMIT 300))") fun trim()
    @Transaction fun replaceAll(l: List<HistoryItem>) { clear(); putAll(l) }
}

@Dao
interface FavDao {
    @Query("SELECT * FROM favs ORDER BY time DESC") fun all(): List<FavItem>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(f: FavItem)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putAll(l: List<FavItem>)
    @Query("DELETE FROM favs WHERE siteKey = :site AND vodId = :id") fun delete(site: String, id: String)
    @Query("DELETE FROM favs") fun clear()
    @Transaction fun replaceAll(l: List<FavItem>) { clear(); putAll(l) }
}
