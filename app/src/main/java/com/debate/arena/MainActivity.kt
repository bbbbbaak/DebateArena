package com.debate.arena

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.PyException
import com.chaquo.python.Python
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private companion object {
        const val DEFAULT_BASE_URL =
            "https://developer.amd.com.cn/radeon/api/v1/chat/completions"
        const val ANNOUNCEMENT_URL =
            "https://raw.githubusercontent.com/bbbbbaak/DebateArena/main/announcement.json"
        const val ANNOUNCEMENT_PREF = "last_announcement"
    }

    private lateinit var topicInput: TextInputEditText
    private lateinit var roundsInput: TextInputEditText
    private lateinit var startButton: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var outputText: MaterialTextView

    // 设置区
    private lateinit var baseUrlInput: TextInputEditText
    private lateinit var key1Input: TextInputEditText
    private lateinit var key2Input: TextInputEditText
    private lateinit var key3Input: TextInputEditText
    private lateinit var key4Input: TextInputEditText
    private lateinit var key5Input: TextInputEditText
    private lateinit var copyButton: MaterialButton

    private val prefs by lazy {
        getSharedPreferences("api_config", Context.MODE_PRIVATE)
    }

    // 默认兜底密钥（三路路由，可被界面覆盖）
    private val defaultKeys = listOf(
        "rc-849d7abd9a825855164d89d55149ee373c4d2297ba38d8b0",
        "rc-10739e97a307f9a7530d5e62dbb5c1ec908e4232ae5c409a",
        "rc-004e6ac7ad018f59d598d90c3e2ded35b745c83c49977213",
        "rc-fecf24ec47e0697f77cbdab2fbca56678c66d1793c1fef1e",
        "rc-80c2a61ec47e0697f77cbdab2fbca56678c66d1793c1fef1e",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val toolbar: MaterialToolbar = findViewById(R.id.toolbar)
        toolbar.title = getString(R.string.app_name)

        topicInput = findViewById(R.id.topicInput)
        roundsInput = findViewById(R.id.roundsInput)
        startButton = findViewById(R.id.startButton)
        progress = findViewById(R.id.progress)
        outputText = findViewById(R.id.outputText)

        baseUrlInput = findViewById(R.id.baseUrlInput)
        key1Input = findViewById(R.id.key1Input)
        key2Input = findViewById(R.id.key2Input)
        key3Input = findViewById(R.id.key3Input)
        key4Input = findViewById(R.id.key4Input)
        key5Input = findViewById(R.id.key5Input)
        copyButton = findViewById(R.id.copyButton)

        loadSavedConfig()

        startButton.setOnClickListener { runDebate() }
        copyButton.setOnClickListener { copyResult(it) }

        fetchAnnouncement()
    }

    // 从 GitHub 拉取云公告并弹窗显示（失败静默，不打扰使用）
    private fun fetchAnnouncement() {
        lifecycleScope.launch {
            try {
                val jsonStr = withContext(Dispatchers.IO) {
                    fetchUrl(ANNOUNCEMENT_URL)
                }
                if (jsonStr.isNullOrBlank()) return@launch
                val obj = JSONObject(jsonStr)
                val title = obj.optString("title", "云公告")
                val message = obj.optString("message", "")
                val severity = obj.optString("severity", "info")

                // 只在内容变化时弹一次
                val last = prefs.getString(ANNOUNCEMENT_PREF, "")
                if (jsonStr == last) return@launch
                prefs.edit().putString(ANNOUNCEMENT_PREF, jsonStr).apply()

                AlertDialog.Builder(this@MainActivity)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton("知道了", null)
                    .show()
            } catch (e: Exception) {
                // 网络失败或公告不可用 -> 静默
            }
        }
    }

    private fun fetchUrl(urlStr: String): String? {
        return try {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "DebateArena-Android")
            val code = conn.responseCode
            if (code == 200) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (e: Exception) {
            null
        }
    }

    private fun loadSavedConfig() {
        baseUrlInput.setText(prefs.getString("base_url", DEFAULT_BASE_URL))
        key1Input.setText(prefs.getString("key1", defaultKeys.getOrElse(0) { "" }))
        key2Input.setText(prefs.getString("key2", defaultKeys.getOrElse(1) { "" }))
        key3Input.setText(prefs.getString("key3", defaultKeys.getOrElse(2) { "" }))
        key4Input.setText(prefs.getString("key4", defaultKeys.getOrElse(3) { "" }))
        key5Input.setText(prefs.getString("key5", defaultKeys.getOrElse(4) { "" }))
    }

    private fun saveConfig() {
        prefs.edit()
            .putString("base_url", baseUrlInput.text?.toString()?.trim() ?: "")
            .putString("key1", key1Input.text?.toString()?.trim() ?: "")
            .putString("key2", key2Input.text?.toString()?.trim() ?: "")
            .putString("key3", key3Input.text?.toString()?.trim() ?: "")
            .putString("key4", key4Input.text?.toString()?.trim() ?: "")
            .putString("key5", key5Input.text?.toString()?.trim() ?: "")
            .apply()
    }

    private fun runDebate() {
        val topic = topicInput.text?.toString()?.trim().orEmpty()
        if (topic.isEmpty()) {
            toast("请输入辩论议题")
            return
        }
        val rounds = (roundsInput.text?.toString()?.toIntOrNull() ?: 5)
            .coerceIn(1, 10)

        saveConfig()

        val baseUrl = baseUrlInput.text?.toString()?.trim().orEmpty()
        val keys = listOf(
            key1Input.text?.toString()?.trim().orEmpty(),
            key2Input.text?.toString()?.trim().orEmpty(),
            key3Input.text?.toString()?.trim().orEmpty(),
            key4Input.text?.toString()?.trim().orEmpty(),
            key5Input.text?.toString()?.trim().orEmpty(),
        ).filter { it.isNotEmpty() }
        if (baseUrl.isEmpty()) {
            toast("请填写 Base URL")
            return
        }
        if (keys.isEmpty()) {
            toast("请至少填写一个 API Key")
            return
        }

        // 界面锁住
        startButton.isEnabled = false
        startButton.text = "辩论进行中…"
        progress.isVisible = true
        outputText.text = ""

        lifecycleScope.launch {
            val pyModule = Python.getInstance().getModule("main")
            val cfg = mapOf(
                "base_url" to baseUrl,
                "keys" to keys,
            )
            try {
                val result = withContext(Dispatchers.IO) {
                    pyModule.callAttr("debate", topic, rounds, cfg)
                }
                val ok = result.asMap()["ok"] as? Boolean ?: false
                val logText = result.asMap()["log"] as? String ?: ""
                val resultText = result.asMap()["result"] as? String ?: ""
                val err = result.asMap()["error"] as? String

                outputText.text = logText
                if (ok) {
                    saveToFile(resultText)
                    toast("辩论完成，结果已保存到文件")
                } else {
                    toast("失败：" + (err ?: "未知错误"))
                }
            } catch (e: PyException) {
                outputText.text = "Python 异常：\n" + (e.message ?: e.toString())
                toast("Python 调用失败")
            } catch (e: Exception) {
                outputText.text = "异常：\n" + (e.message ?: e.toString())
                toast("发生错误")
            } finally {
                startButton.isEnabled = true
                startButton.text = "开始辩论"
                progress.isVisible = false
            }
        }
    }

    private fun saveToFile(markdown: String) {
        val dir = File(getExternalFilesDir(null), "debates")
        if (!dir.exists()) dir.mkdirs()
        val name = "debate_%d.md".format(System.currentTimeMillis())
        File(dir, name).writeText(markdown)
    }

    fun copyResult(view: android.view.View) {
        val text = outputText.text?.toString().orEmpty()
        if (text.isEmpty()) {
            toast("暂无可复制内容")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("debate_result", text))
        toast("已复制到剪贴板")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
