package com.example.pricemonitor

import android.content.Context
import android.content.SharedPreferences

class PrefsManager(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("mow_prices_prefs", Context.MODE_PRIVATE)

    var ymBusinessId: String
        get() = prefs.getString("ym_business_id", "") ?: ""
        set(value) = prefs.edit().putString("ym_business_id", value.trim()).apply()

    var ymApiKey: String
        get() = prefs.getString("ym_api_key", "") ?: ""
        set(value) = prefs.edit().putString("ym_api_key", value.trim()).apply()

    var ozonClientId: String
        get() = prefs.getString("ozon_client_id", "") ?: ""
        set(value) = prefs.edit().putString("ozon_client_id", value.trim()).apply()

    var ozonApiKey: String
        get() = prefs.getString("ozon_api_key", "") ?: ""
        set(value) = prefs.edit().putString("ozon_api_key", value.trim()).apply()

    var wbToken: String
        get() = prefs.getString("wb_token", "") ?: ""
        set(value) = prefs.edit().putString("wb_token", value.trim()).apply()

    var isBackgroundMonitoringEnabled: Boolean
        get() = prefs.getBoolean("bg_monitoring_enabled", true)
        set(value) = prefs.edit().putBoolean("bg_monitoring_enabled", value).apply()

    /** Проверять витрину Ozon через WebView и в фоне (только для товаров с заданным порогом). */
    var bgOzonWebViewEnabled: Boolean
        get() = prefs.getBoolean("bg_ozon_webview_enabled", false)
        set(value) = prefs.edit().putBoolean("bg_ozon_webview_enabled", value).apply()

    /** Необязательно: ID магазина(ов) Яндекс Маркета через запятую. Пусто — определяется автоматически. */
    var ymCampaignId: String
        get() = prefs.getString("ym_campaign_id", "") ?: ""
        set(value) = prefs.edit().putString("ym_campaign_id", value.trim()).apply()

    /** Не перезагружать цену витрины чаще, чем раз в N минут (0 — всегда). */
    var storefrontTtlMinutes: Int
        get() = prefs.getInt("storefront_ttl_min", 30)
        set(value) = prefs.edit().putInt("storefront_ttl_min", value.coerceIn(0, 24 * 60)).apply()
}
