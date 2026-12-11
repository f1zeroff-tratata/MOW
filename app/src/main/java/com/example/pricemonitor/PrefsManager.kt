package com.example.pricemonitor

import android.content.Context

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("mp_keys", Context.MODE_PRIVATE)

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
}
