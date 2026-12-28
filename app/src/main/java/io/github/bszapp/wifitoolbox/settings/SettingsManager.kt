package io.github.bszapp.wifitoolbox.settings

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import io.github.bszapp.wifitoolbox.BuildConfig
import io.github.bszapp.wifitoolbox.contract.settings.SettingsManagerBase
import org.json.JSONObject
import java.io.File

class SettingsManager(context: Context) : SettingsManagerBase() {
    private val settingsFile = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
    private val versionCode = BuildConfig.VERSION_CODE.toLong()

    init {
        load()
        bindAutoSave()
    }

    private fun load() {
        val json = runCatching { JSONObject(settingsFile.readFully().toString(Charsets.UTF_8)) }
            .onFailure { if (it !is java.io.FileNotFoundException) Log.w(TAG, "读取设置文件失败，使用默认设置", it) }
            .getOrNull()
        loadFromJson(json)
    }

    @Synchronized
    override fun save() {
        runCatching {
            val bytes = exportJson(lastVersion = versionCode).toString().toByteArray(Charsets.UTF_8)
            val output = settingsFile.startWrite()
            try {
                output.write(bytes)
                settingsFile.finishWrite(output)
            } catch (failure: Throwable) {
                settingsFile.failWrite(output)
                throw failure
            }
        }.onFailure {
            Log.e(TAG, "保存设置文件失败：${settingsFile.baseFile.absolutePath}", it)
        }
    }

    companion object {
        private const val TAG = "SettingsManager"
        private const val FILE_NAME = "settings.json"
    }
}
