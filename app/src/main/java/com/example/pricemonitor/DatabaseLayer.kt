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
    val lastAlertSignature: String? = null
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

@Database(entities = [UnifiedProduct::class], version = 4, exportSchema = false)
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
                    // Миграция 3 -> 4 сохраняет пороги уведомлений; полный сброс остаётся
                    // только для совсем старых версий схемы.
                    .addMigrations(MIGRATION_3_4)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
