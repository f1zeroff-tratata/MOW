package com.example.pricemonitor

import android.content.Context
import androidx.room.*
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
    val ozonRawDebug: String? = null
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

@Database(entities = [UnifiedProduct::class], version = 3, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun productDao(): ProductDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "price_monitor_db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
        }
    }
}
