package com.eta.xiaobu.bridge

import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private val settingsUri: Uri = Uri.parse("content://com.eta.xiaobu.bridge.settings")

    private lateinit var routeContainer: LinearLayout
    private lateinit var thinkingToggle: MaterialButtonToggleGroup
    private lateinit var modeToggle: MaterialButtonToggleGroup
    private lateinit var switchShowEta: MaterialSwitch
    private lateinit var switchBridgeOverlay: MaterialSwitch
    private lateinit var a11yDot: TextView
    private lateinit var a11yStatus: TextView
    private lateinit var previewText: TextView

    private class RouteRow(val status: TextView, val group: MaterialButtonToggleGroup)

    private val rows = LinkedHashMap<String, RouteRow>()
    private var binding = false
    private var snackbar: Snackbar? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        // Edge-to-edge: 给根容器留出状态栏/刘海与导航栏 inset，内容不被系统栏遮挡
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        applySystemBarAppearance()

        routeContainer = findViewById(R.id.route_container)
        thinkingToggle = findViewById(R.id.thinking_toggle)
        modeToggle = findViewById(R.id.mode_toggle)
        switchShowEta = findViewById(R.id.switch_show_eta)
        switchBridgeOverlay = findViewById(R.id.switch_bridge_overlay)
        a11yDot = findViewById(R.id.a11y_dot)
        a11yStatus = findViewById(R.id.a11y_status)
        previewText = findViewById(R.id.preview_text)
        previewText.typeface = Typeface.MONOSPACE
        disableSaveState(thinkingToggle)
        disableSaveState(modeToggle)
        switchShowEta.isSaveEnabled = false
        switchBridgeOverlay.isSaveEnabled = false

        buildRoutingRows()
        setupBatchButtons()
        setupBehavior()
        setupStatusAndPreview()
        refreshAllUi()
    }

    override fun onResume() {
        super.onResume()
        refreshA11yStatus()
        if (::previewText.isInitialized && previewText.visibility == View.VISIBLE) updatePreview()
    }

    private fun applySystemBarAppearance() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    // ---------------------------------------------------------------- 路由列表

    private fun buildRoutingRows() {
        val inflater = LayoutInflater.from(this)
        val categories = SettingsStore.categories
        categories.forEachIndexed { index, (key, label) ->
            val row = inflater.inflate(R.layout.item_route, routeContainer, false)
            row.findViewById<TextView>(R.id.route_title).text = label
            val status = row.findViewById<TextView>(R.id.route_status)
            val group = row.findViewById<MaterialButtonToggleGroup>(R.id.route_toggle)
            disableSaveState(group)
            group.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (binding || !isChecked) return@addOnButtonCheckedListener
                val value = if (checkedId == R.id.btn_route_eta) "eta" else "xiaobu"
                saveSetting(key, value)
                updateRouteStatus(key, status, value)
                showSaved()
            }
            rows[key] = RouteRow(status, group)
            routeContainer.addView(row)
            if (index < categories.size - 1) {
                val divider = MaterialDivider(this)
                divider.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                routeContainer.addView(divider)
            }
        }
    }

    private fun ownerLabel(value: String): String = if (value == "eta") "Eta" else "小布"

    /** 禁止系统恢复控件勾选状态，避免配置变更（深色模式等）重建时触发监听误写设置 */
    private fun disableSaveState(view: View) {
        view.isSaveEnabled = false
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) disableSaveState(view.getChildAt(i))
        }
    }

    private fun updateRouteStatus(key: String, status: TextView, value: String) {
        val def = SettingsStore.defaultFor(key)
        if (value == def) {
            status.text = "默认：${ownerLabel(def)}"
            status.setTextColor(
                MaterialColors.getColor(status, com.google.android.material.R.attr.colorOnSurfaceVariant, 0x8A000000.toInt())
            )
        } else {
            status.text = "已改为 ${ownerLabel(value)}"
            status.setTextColor(
                MaterialColors.getColor(status, com.google.android.material.R.attr.colorPrimary, 0xFF6750A4.toInt())
            )
        }
    }

    private fun setupBatchButtons() {
        findViewById<View>(R.id.btn_all_xiaobu).setOnClickListener {
            setAllCategories("xiaobu", "已全部交给小布")
        }
        findViewById<View>(R.id.btn_all_eta).setOnClickListener {
            setAllCategories("eta", "已全部交给 Eta")
        }
        findViewById<View>(R.id.btn_reset).setOnClickListener {
            resetAllToDefaults()
        }
    }

    private fun setAllCategories(value: String, message: String) {
        binding = true
        for ((key, _) in SettingsStore.categories) {
            SettingsStore.set(this, key, value)
            rows[key]?.let {
                it.group.check(if (value == "eta") R.id.btn_route_eta else R.id.btn_route_xiaobu)
                updateRouteStatus(key, it.status, value)
            }
        }
        binding = false
        contentResolver.notifyChange(settingsUri, null)
        if (previewText.visibility == View.VISIBLE) updatePreview()
        showSnackbar(message)
    }

    private fun resetAllToDefaults() {
        binding = true
        for ((key, _) in SettingsStore.categories) {
            SettingsStore.set(this, key, SettingsStore.defaultFor(key))
        }
        SettingsStore.set(this, SettingsStore.SHOW_ETA_UI, SettingsStore.defaultFor(SettingsStore.SHOW_ETA_UI))
        SettingsStore.set(this, SettingsStore.ETA_UI_MODE, SettingsStore.defaultFor(SettingsStore.ETA_UI_MODE))
        SettingsStore.set(this, SettingsStore.BRIDGE_OVERLAY, SettingsStore.defaultFor(SettingsStore.BRIDGE_OVERLAY))
        SettingsStore.set(this, SettingsStore.ETA_THINKING, SettingsStore.defaultFor(SettingsStore.ETA_THINKING))
        binding = false
        refreshAllUi()
        contentResolver.notifyChange(settingsUri, null)
        showSnackbar("已恢复默认设置")
    }

    // ---------------------------------------------------------------- 转接行为

    private fun thinkingCheckId(value: String): Int = when (value) {
        "low" -> R.id.btn_think_low
        "medium" -> R.id.btn_think_medium
        "high" -> R.id.btn_think_high
        else -> R.id.btn_think_off
    }

    private fun setupBehavior() {
        thinkingToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (binding || !isChecked) return@addOnButtonCheckedListener
            val value = when (checkedId) {
                R.id.btn_think_low -> "low"
                R.id.btn_think_medium -> "medium"
                R.id.btn_think_high -> "high"
                else -> "off"
            }
            saveSetting(SettingsStore.ETA_THINKING, value)
            showSaved()
        }
        modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (binding || !isChecked) return@addOnButtonCheckedListener
            val value = if (checkedId == R.id.btn_mode_fg) "foreground" else "background"
            saveSetting(SettingsStore.ETA_UI_MODE, value)
            showSaved()
        }
        switchShowEta.setOnCheckedChangeListener { _, isChecked ->
            if (binding) return@setOnCheckedChangeListener
            saveSetting(SettingsStore.SHOW_ETA_UI, if (isChecked) "1" else "0")
            showSaved()
        }
        switchBridgeOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (binding) return@setOnCheckedChangeListener
            saveSetting(SettingsStore.BRIDGE_OVERLAY, if (isChecked) "1" else "0")
            showSaved()
        }
    }

    private fun refreshAllUi() {
        binding = true
        for ((key, _) in SettingsStore.categories) {
            val value = SettingsStore.get(this, key)
            rows[key]?.let {
                it.group.check(if (value == "eta") R.id.btn_route_eta else R.id.btn_route_xiaobu)
                updateRouteStatus(key, it.status, value)
            }
        }
        thinkingToggle.check(thinkingCheckId(SettingsStore.get(this, SettingsStore.ETA_THINKING)))
        modeToggle.check(
            if (SettingsStore.get(this, SettingsStore.ETA_UI_MODE) == "foreground") R.id.btn_mode_fg
            else R.id.btn_mode_bg
        )
        switchShowEta.isChecked = SettingsStore.get(this, SettingsStore.SHOW_ETA_UI) != "0"
        switchBridgeOverlay.isChecked = SettingsStore.get(this, SettingsStore.BRIDGE_OVERLAY) == "1"
        binding = false
        if (previewText.visibility == View.VISIBLE) updatePreview()
    }

    // ---------------------------------------------------------------- 状态与预览

    private fun setupStatusAndPreview() {
        findViewById<View>(R.id.btn_preview).setOnClickListener {
            if (previewText.visibility == View.VISIBLE) {
                previewText.visibility = View.GONE
            } else {
                updatePreview()
                previewText.visibility = View.VISIBLE
            }
        }
    }

    private fun updatePreview() {
        val raw = SettingsStore.toJson(this)
        previewText.text = try {
            JSONObject(raw).toString(2)
        } catch (e: Exception) {
            raw
        }
    }

    private fun refreshA11yStatus() {
        val connected = BridgeAccessibilityService.instance != null
        val enabled = isBridgeA11yEnabled()
        val text: String
        val colorRes: Int
        when {
            connected -> {
                text = "无障碍服务：已连接"
                colorRes = R.color.dot_on
            }
            enabled -> {
                text = "无障碍服务：已启用，等待连接"
                colorRes = R.color.dot_off
            }
            else -> {
                text = "无障碍服务：未启用"
                colorRes = R.color.dot_off
            }
        }
        a11yStatus.text = text
        a11yDot.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun isBridgeA11yEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.startsWith("$packageName/") }
    }

    // ---------------------------------------------------------------- 公共

    private fun saveSetting(key: String, value: String) {
        SettingsStore.set(this, key, value)
        contentResolver.notifyChange(settingsUri, null)
        if (previewText.visibility == View.VISIBLE) updatePreview()
    }

    private fun showSaved() {
        showSnackbar("已保存")
    }

    private fun showSnackbar(message: String) {
        snackbar?.dismiss()
        snackbar = Snackbar.make(findViewById(R.id.root), message, Snackbar.LENGTH_SHORT).also { it.show() }
    }
}
