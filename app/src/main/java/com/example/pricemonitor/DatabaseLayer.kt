package com.example.pricemonitor

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "products")
data class UnifiedProduct(
    @PrimaryKey val vendorCode: String,
    val name: String,
    val ymPrice: Double? = null,
    val ymBuyerPrice: Double? = null,
    val ozonProductId: Long? = null,
    val ozonSku: Long? = null,
    val ozonPrice: Double? = null,
    val ozonBuyerPrice: Double? = null,
    val wbNmId: Long? = null,
    val wbPrice: Double? = null,
    val wbBuyerPrice: Double? = null,
    val minBuyerPriceThreshold: Double? = null,
    val ozonRawDebug: String? = null,
    // --- добавлено в версии БД 4 ---
    /** Цена продавца Ozon (поле price из API) — именно её можно менять через API. */
    val ozonSellerPrice: Double? = null,
    /** Базовая цена WB до скидки продавца. */
    val wbBasePrice: Double? = null,
    /** Скидка продавца WB, % — сохраняется при изменении цены. */
    val wbDiscount: Int? = null,
    /** Подпись последнего отправленного уведомления (защита от повторов). */
    val lastAlertSignature: String? = null,
    // --- добавлено в версии БД 5 ---
    /** Диагностика цен Яндекс Маркета (кабинет / магазин). */
    val ymRawDebug: String? = null,
    // --- добавлено в версии БД 6 ---
    /** Ссылка на карточку товара на market.yandex.ru (задаётся вручную, иначе строится по данным API). */
    val ymPageUrl: String? = null,
    val ymMarketSku: Long? = null,
    val ymModelId: Long? = null
)

@Dao
interface ProductDao {
    @Query("SELECT * FROM products ORDER BY name ASC")
    fun getAllProductsFlow(): Flow<List<UnifiedProduct>>

    @Query("SELECT * FROM products")
    suspend fun getAllProductsList(): List<UnifiedProduct>

    @Query("SELECT * FROM products WHERE vendorCode = :code LIMIT 1")
    suspend fun getProductByCode(code: String): UnifiedProduct?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(products: List<UnifiedProduct>)

    @Update
    suspend fun updateProduct(product: UnifiedProduct)
}

private val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE products ADD COLUMN ozonSellerPrice REAL")
        db.execSQL("ALTER TABLE products ADD COLUMN wbBasePrice REAL")
        db.execSQL("ALTER TABLE products ADD COLUMN wbDiscount INTEGER")
        db.execSQL("ALTER TABLE products ADD COLUMN lastAlertSignature TEXT")
    }
}

private val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE products ADD COLUMN ymRawDebug TEXT")
    }
}

private val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE products ADD COLUMN ymPageUrl TEXT")
        db.execSQL("ALTER TABLE products ADD COLUMN ymMarketSku INTEGER")
        db.execSQL("ALTER TABLE products ADD COLUMN ymModelId INTEGER")
    }
}

@Database(entities = [UnifiedProduct::class], version = 6, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun productDao(): ProductDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "price_monitor_db"
                )
                    // Миграции 3 -> 4 -> 5 сохраняют пороги уведомлений; полный сброс остаётся
                    // только для совсем старых версий схемы.
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
