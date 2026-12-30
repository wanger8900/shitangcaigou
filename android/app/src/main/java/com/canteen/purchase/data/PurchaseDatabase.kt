package com.canteen.purchase.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        OrderEntity::class,
        OrderLineEntity::class,
        ReweighEventEntity::class,
        PhotoEntity::class,
        SyncStateEntity::class,
        OrderReviewStateEntity::class
    ],
    version = 6,
    exportSchema = false
)
abstract class PurchaseDatabase : RoomDatabase() {
    abstract fun purchaseDao(): PurchaseDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_states` (" +
                        "`itemKey` TEXT NOT NULL, `itemType` TEXT NOT NULL, " +
                        "`orderNo` TEXT NOT NULL, `ownerUsername` TEXT, " +
                        "`status` TEXT NOT NULL, `attempts` INTEGER NOT NULL, " +
                        "`lastError` TEXT, `serverReceivedAt` TEXT, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`itemKey`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_sync_states_orderNo` " +
                        "ON `sync_states` (`orderNo`)"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `orders` ADD COLUMN `ownerUsername` TEXT")
                db.execSQL(
                    "ALTER TABLE `sync_states` ADD COLUMN `retryable` INTEGER NOT NULL DEFAULT 1"
                )
                // 旧第二阶段已同步/已归属的采购单从 order 同步状态回填归属，避免升级后归属丢失。
                db.execSQL(
                    "UPDATE `orders` SET `ownerUsername` = (" +
                        "SELECT `ownerUsername` FROM `sync_states` " +
                        "WHERE `sync_states`.`itemKey` = 'ORDER:' || `orders`.`orderNo` LIMIT 1" +
                        ") WHERE `ownerUsername` IS NULL AND EXISTS (" +
                        "SELECT 1 FROM `sync_states` " +
                        "WHERE `sync_states`.`itemKey` = 'ORDER:' || `orders`.`orderNo` " +
                        "AND `sync_states`.`ownerUsername` IS NOT NULL)"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // R2：新增按账号离线保存的审核结果/有效版本快照；不改动旧订单、复称、照片与队列。
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `order_review_states` (" +
                        "`orderNo` TEXT NOT NULL, `ownerUsername` TEXT NOT NULL, " +
                        "`payloadJson` TEXT NOT NULL, `effectiveVersion` INTEGER NOT NULL, " +
                        "`latestEventVersion` INTEGER NOT NULL, `reviewStatus` TEXT NOT NULL, " +
                        "`correctionStatus` TEXT NOT NULL, `weekStart` TEXT, `weekEnd` TEXT, " +
                        "`weeklyStatus` TEXT, `syncedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`orderNo`, `ownerUsername`))"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 物品分类：可空加列；旧行分类为 NULL，读取/上送时归一为「其他」。
                // 不改金额、行号、照片、复称、报销字段与同步顺序。
                db.execSQL("ALTER TABLE `order_lines` ADD COLUMN `category` TEXT")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // R9 v1 单图协议：照片成品哈希/尺寸/宽高/协议标识均为可空加列；
                // 历史双图记录这些列为 NULL，不回填、不删除旧原图/水印路径，不破坏既有口径。
                db.execSQL("ALTER TABLE `photos` ADD COLUMN `finalSha256` TEXT")
                db.execSQL("ALTER TABLE `photos` ADD COLUMN `finalSize` INTEGER")
                db.execSQL("ALTER TABLE `photos` ADD COLUMN `width` INTEGER")
                db.execSQL("ALTER TABLE `photos` ADD COLUMN `height` INTEGER")
                db.execSQL("ALTER TABLE `photos` ADD COLUMN `protocol` TEXT")
            }
        }

        fun create(context: Context): PurchaseDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                PurchaseDatabase::class.java,
                "canteen_purchase.db"
            ).addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6
            ).build()
    }
}