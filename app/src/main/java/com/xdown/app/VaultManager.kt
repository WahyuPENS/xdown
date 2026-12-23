package com.xdown.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class VaultItem(
    val id: String,
    val name: String,
    val uriString: String,
    val filePath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val timestamp: Long,
    val isAudio: Boolean,
    val isPrivate: Boolean
)

class VaultManager(context: Context) {

    private val prefs = context.getSharedPreferences("xdown_vault_v2", Context.MODE_PRIVATE)
    private val dateFmt = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())

    fun getItems(): MutableList<VaultItem> {
        val raw = prefs.getString("items", "[]") ?: "[]"
        val result = mutableListOf<VaultItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    VaultItem(
                        id = obj.optString("id"),
                        name = obj.optString("name"),
                        uriString = obj.optString("uriString"),
                        filePath = obj.optString("filePath"),
                        mimeType = obj.optString("mimeType", "video/mp4"),
                        sizeBytes = obj.optLong("sizeBytes", 0L),
                        timestamp = obj.optLong("timestamp", 0L),
                        isAudio = obj.optBoolean("isAudio", false),
                        isPrivate = obj.optBoolean("isPrivate", false)
                    )
                )
            }
        } catch (_: Exception) {}
        return result
    }

    fun addItem(item: VaultItem) {
        val list = getItems()
        list.add(0, item)
        saveItems(list.take(150))
    }

    fun removeItem(id: String) {
        val list = getItems().filterNot { it.id == id }
        saveItems(list)
    }

    private fun saveItems(items: List<VaultItem>) {
        val arr = JSONArray()
        items.forEach {
            val obj = JSONObject().apply {
                put("id", it.id)
                put("name", it.name)
                put("uriString", it.uriString)
                put("filePath", it.filePath)
                put("mimeType", it.mimeType)
                put("sizeBytes", it.sizeBytes)
                put("timestamp", it.timestamp)
                put("isAudio", it.isAudio)
                put("isPrivate", it.isPrivate)
            }
            arr.put(obj)
        }
        prefs.edit().putString("items", arr.toString()).apply()
    }

    fun formatMeta(item: VaultItem): String {
        val sizeStr = when {
            item.sizeBytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", item.sizeBytes / (1024.0 * 1024.0 * 1024.0))
            item.sizeBytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", item.sizeBytes / (1024.0 * 1024.0))
            item.sizeBytes >= 1024L -> "${item.sizeBytes / 1024L} KB"
            else -> "${item.sizeBytes} B"
        }
        val dateStr = dateFmt.format(Date(item.timestamp))
        return "$sizeStr · $dateStr"
    }
}
