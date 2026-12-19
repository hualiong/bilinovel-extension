package eu.kanade.tachiyomi.extension.zh.bilinovel

import android.content.Context
import android.content.DialogInterface
import android.content.SharedPreferences
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat

const val PREF_POPULAR_DISPLAY = "POPULAR_DISPLAY"
const val PREF_SCREEN_STYLE = "SCREEN_STYLE"
const val PREF_DISPLAY_TRADITIONAL = "DISPLAY_TRADITIONAL"
const val PREF_DESCRIPTION = "DESCRIPTION"
const val PREF_DARK_MODE = "DARK_MODE_V2"
const val PREF_RATE_LIMIT = "RATE_LIMIT"
const val PREF_ACCOUNT = "ACCOUNT"
const val PREF_PASSWORD = "PASSWORD"
const val PREF_AUTO_BOOKMARK = "AUTO_BOOKMARK"

/** Derived from [PREF_AUTO_BOOKMARK]: shown and asked only while that one is on. */
const val PREF_AUTO_ADD_BOOKCASE = "AUTO_ADD_BOOKCASE"
const val PREF_LOAD_ALL_IMAGES = "LOAD_ALL_IMAGES"

/** The client code shown in the app source's settings; the learned name stays hidden. */
const val PREF_SESSION_RESET = "SESSION_RESET"
const val PREF_VERSION_CODE = "CLIENT_VERSION_CODE"
const val PREF_VERSION_NAME = "VERSION_NAME"

/** Everything the settings screen owns, so the two files can be kept in step with each other. */
val SHARED_PREF_KEYS = setOf(
    PREF_POPULAR_DISPLAY,
    PREF_SCREEN_STYLE,
    PREF_DISPLAY_TRADITIONAL,
    PREF_DESCRIPTION,
    PREF_DARK_MODE,
    PREF_RATE_LIMIT,
    PREF_ACCOUNT,
    PREF_PASSWORD,
    PREF_AUTO_BOOKMARK,
    PREF_AUTO_ADD_BOOKCASE,
    PREF_LOAD_ALL_IMAGES,
    PREF_VERSION_CODE,
)

val STYLE_REGEX = Regex("^#[0-9A-F]{6} #[0-9A-F]{6} (?:\\d+|\\d+\\.\\d+) (?:\\d+|\\d+\\.\\d+)$", RegexOption.IGNORE_CASE)
val RATE_LIMIT_REGEX = Regex("^[1-9]\\d*/[1-9]\\d*$")

/** Background, text colour, heading size and body size; the renderer reads the same default. */
const val DEFAULT_SCREEN_STYLE = "#FAFAF8 #000000 56 40"

/** The sizes the extension shipped before the renderer took the light novel layout. */
private const val LEGACY_HEADING_SIZE = 52f
private const val LEGACY_BODY_SIZE = 30f

private const val DARK_APP = "app"
private const val DARK_ALWAYS = "always"
private const val DARK_NEVER = "never"

val DEFAULT_SET = setOf("A", "B", "C")

private const val LOGIN_ADVICE = "未登录（App 端强烈推荐登录账号）"
private const val LOGIN_DIALOG = "App 端内的非原创作品要登录才能看，无账号的用户建议还是用网页端"

/**
 * Carries the settings of an older extension version over to the current defaults.
 *
 * The two sizes are judged on their own: a size still sitting at the old default is one the reader
 * never changed, so it follows the new default, while a size they set themselves is left alone. The
 * colours they chose are kept. The old dark mode was a switch, and becomes a choice.
 */
fun SharedPreferences.migratePreferences() {
    // Earlier releases stored the learned version pair here; a new default pair now ships with the
    // extension, so drop the old pair once and let the new defaults take effect instead.
    if (contains("VERSION_CODE")) {
        edit().remove("VERSION_CODE").remove(PREF_VERSION_CODE).remove(PREF_VERSION_NAME).apply()
    }
    // The old key held a switch and had no "follow the reader" option; the new key holds a choice.
    val legacyDark = all["DARK_MODE"]
    if (legacyDark is Boolean && !contains(PREF_DARK_MODE)) {
        edit().putString(PREF_DARK_MODE, if (legacyDark) DARK_ALWAYS else DARK_NEVER).apply()
    }
    val style = getString(PREF_SCREEN_STYLE, null)?.split(' ') ?: return
    if (style.size != 4) return
    val sizes = DEFAULT_SCREEN_STYLE.split(' ')
    val heading = if (style[2].toFloatOrNull() == LEGACY_HEADING_SIZE) sizes[2] else style[2]
    val body = if (style[3].toFloatOrNull() == LEGACY_BODY_SIZE) sizes[3] else style[3]
    if (heading == style[2] && body == style[3]) return
    edit().putString(PREF_SCREEN_STYLE, "${style[0]} ${style[1]} $heading $body").apply()
}

/** Whether a rendered page should be dark; "跟随 Mihon" falls back to the system. */
fun isDark(pref: SharedPreferences, appDark: Boolean?, systemDark: Boolean) = when (pref.getString(PREF_DARK_MODE, DARK_APP)) {
    DARK_ALWAYS -> true
    DARK_NEVER -> false
    else -> appDark ?: systemDark
}

/**
 * Mihon's screen persists into the source's own file, while both sources read one shared file.
 * Every change is mirrored into [this], and the screen's file is synced back from it on open.
 */
internal fun SharedPreferences.mirror(key: String, value: Any?) = edit().apply {
    when (value) {
        is Boolean -> putBoolean(key, value)
        is Int -> putInt(key, value)
        is String -> putString(key, value)
        is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
        null -> remove(key)
    }
}.apply()

/** The compile stub lacks the Context constructor the real androidx class has had forever. */
private fun plainPreference(context: Context): Preference = Preference::class.java.getConstructor(Context::class.java).newInstance(context)

/** The badge beside the login item: a live session, a recorded failure, or the plain advice. */
enum class LoginStatus { PENDING, ACTIVE, FAILED, NONE }

fun loginSummary(pref: SharedPreferences, status: LoginStatus, error: String?): String {
    val account = pref.getString(PREF_ACCOUNT, null)?.takeIf(String::isNotBlank) ?: return LOGIN_ADVICE
    return when (status) {
        LoginStatus.PENDING -> "登录中......"
        LoginStatus.ACTIVE -> "已登录：$account"
        LoginStatus.FAILED -> "登录失败：" + error?.takeIf(String::isNotBlank)
        LoginStatus.NONE -> LOGIN_ADVICE
    }
}

/** One dialog for both fields, so a credential pair is only ever saved as a pair. */
private fun showLoginDialog(context: Context, pref: SharedPreferences, onSaved: () -> Unit) {
    val density = context.resources.displayMetrics.density
    fun dp(value: Int) = (value * density).toInt()

    val account = EditText(context).apply {
        inputType = InputType.TYPE_CLASS_TEXT
        hint = "用户名或邮箱"
        setText(pref.getString(PREF_ACCOUNT, "") ?: "")
    }
    val password = EditText(context).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        hint = "登录密码"
        setText(pref.getString(PREF_PASSWORD, "") ?: "")
    }

    val box = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), 0, dp(24), 0)
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        addView(account)
        addView(password)
    }

    val dialog = android.app.AlertDialog.Builder(context)
        .setTitle("登录账号")
        .setMessage(LOGIN_DIALOG)
        .setView(box)
        .setPositiveButton("登录", null)
        .setNegativeButton("退出账号", null)
        .create()

    dialog.setOnShowListener {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val user = account.text.toString().trim()
            val pass = password.text.toString()
            if (user.isEmpty() || pass.isEmpty()) {
                Toast.makeText(context, "账号和密码都不能为空", Toast.LENGTH_SHORT).show()
            } else {
                pref.mirror(PREF_ACCOUNT, user)
                pref.mirror(PREF_PASSWORD, pass)
                dialog.dismiss()
                onSaved()
            }
        }
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
            pref.mirror(PREF_ACCOUNT, "")
            pref.mirror(PREF_PASSWORD, "")
            dialog.dismiss()
            onSaved()
        }
    }
    account.requestFocus()
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dialog.show()
}

fun preferencesInternal(context: Context, pref: SharedPreferences, onCredentialsChanged: () -> Unit, includeLink: Boolean, isLoggedIn: Boolean, loginStatus: () -> LoginStatus, loginError: () -> String?): Array<Preference> {
    val loadAllImages = SwitchPreferenceCompat(context).apply {
        key = PREF_LOAD_ALL_IMAGES
        title = "确保加载所有插图"
        summary = "一旦有插图加载失败，不再用空白图占位，而是直接报错，确保用户可以重试，从而加载完所有插图"
        setDefaultValue(false)
        setOnPreferenceChangeListener { _, newValue ->
            pref.mirror(key, newValue)
            true
        }
    }

    /** Only the books already on the source's shelf are touched; shelving a new one is the choice below. */
    val autoBookmark = SwitchPreferenceCompat(context).apply {
        key = PREF_AUTO_BOOKMARK
        title = "自动同步阅读进度（需登录）"
        summary = "阅读章节时将阅读进度同步到源站书架上已有作品"
        setEnabled(isLoggedIn)
        setDefaultValue(false)
    }

    /**
     * The other half of the old switch: a book the reader never shelved is only put on the shelf
     * when this is on. It means nothing while the sync above is off, so it is hidden then and
     * shown the moment the sync is switched on.
     */
    val autoAddBookcase = SwitchPreferenceCompat(context).apply {
        key = PREF_AUTO_ADD_BOOKCASE
        title = "将新书自动加入书架"
        summary = "阅读不在源站书架上的作品时，先把它加入书架"
        setEnabled(isLoggedIn)
        setDefaultValue(false)
        // setVisible, not isVisible: the compile stub carries the setter and no getter.
        setVisible(pref.getBoolean(PREF_AUTO_BOOKMARK, false))
        setOnPreferenceChangeListener { _, newValue ->
            pref.mirror(key, newValue)
            true
        }
    }
    autoBookmark.setOnPreferenceChangeListener { _, newValue ->
        autoAddBookcase.setVisible(newValue as Boolean)
        pref.mirror(autoBookmark.key, newValue)
        true
    }

    lateinit var login: Preference
    login = plainPreference(context).apply {
        key = PREF_ACCOUNT
        title = "登录账号"
        summary = loginSummary(pref, loginStatus(), loginError())
        setOnPreferenceClickListener {
            showLoginDialog(context, pref) {
                onCredentialsChanged()
                login.summary = loginSummary(pref, loginStatus(), loginError())
            }
            true
        }
    }
    return arrayOf(
        login,
        ListPreference(context).apply {
            key = PREF_POPULAR_DISPLAY
            title = "热门显示内容"
            summary = "%s"
            entries = arrayOf(
                "月点击榜",
                "周点击榜",
                "月推荐榜",
                "周推荐榜",
                "月鲜花榜",
                "周鲜花榜",
                "最新入库",
                "收藏榜",
                "新书榜",
            )
            entryValues = arrayOf(
                "/top/monthvisit/%d.html",
                "/top/weekvisit/%d.html",
                "/top/monthvote/%d.html",
                "/top/weekvote/%d.html",
                "/top/monthflower/%d.html",
                "/top/weekflower/%d.html",
                "/top/postdate/%d.html",
                "/top/goodnum/%d.html",
                "/top/newhot/%d.html",
            )
            setDefaultValue("/top/weekvisit/%d.html")
            setOnPreferenceChangeListener { _, newValue ->
                pref.mirror(key, newValue)
                true
            }
        },
        EditTextPreference(context).apply {
            key = PREF_SCREEN_STYLE
            title = "阅读页样式设置"
            summary = pref.getString(key, DEFAULT_SCREEN_STYLE)!!.split(' ').let {
                "背景色：${it[0]}   |   文本色：${it[1]}\n标题字号：${it[2]}   |   正文字号：${it[3]}"
            }
            dialogMessage = "每项配置用单空格隔开：前两个是颜色样式，格式为十六进制颜色代码，分别配置背景色和文本色；后两个是字号设置，格式为正数，分别配置标题和正文字号\n默认值：$DEFAULT_SCREEN_STYLE"
            setDefaultValue(DEFAULT_SCREEN_STYLE)
            setOnPreferenceChangeListener { _, newValue ->
                if (STYLE_REGEX.matches(newValue as String)) {
                    summary = newValue.split(' ').let { "背景色：${it[0]}   |   文本色：${it[1]}\n标题字号：${it[2]}   |   正文字号：${it[3]}" }
                    pref.mirror(key, newValue)
                    Toast.makeText(context, "已加载章节需清除章节缓存后生效", Toast.LENGTH_LONG).show()
                    true
                } else {
                    Toast.makeText(context, "格式不正确，请检查输入！", Toast.LENGTH_LONG).show()
                    false
                }
            }
        },
        EditTextPreference(context).apply {
            key = PREF_RATE_LIMIT
            title = "请求速率限制"
            summary = pref.getString(key, "10/10")!!.split("/")
                .let { "每 ${it[1]} 秒内允许 ${it[0]} 个请求通过" }
            dialogMessage = "按照 */* 的格式输入，10/2 则代表每 2 秒内允许 10 个请求通过，默认为 10/10"
            setDefaultValue("10/10")
            setOnPreferenceChangeListener { _, newValue ->
                if (RATE_LIMIT_REGEX.matches(newValue as String)) {
                    val split = newValue.split("/")
                    summary = "每 ${split[1]} 秒内允许 ${split[0]} 个请求通过"
                    pref.mirror(key, newValue)
                    Toast.makeText(context, "重启应用后生效", Toast.LENGTH_LONG).show()
                    true
                } else {
                    Toast.makeText(context, "格式错误！请检查输入", Toast.LENGTH_LONG).show()
                    false
                }
            }
        },
        MultiSelectListPreference(context).apply {
            key = PREF_DESCRIPTION
            title = "作品信息显示偏好"
            summary = "设置作品简介中需要显示的额外信息"
            dialogTitle = "勾选需要显示的信息"
            entries = if (includeLink) arrayOf("作品公告", "作品别名", "跳转链接") else arrayOf("作品公告", "作品别名")
            entryValues = if (includeLink) arrayOf("A", "B", "C") else arrayOf("A", "B")
            setDefaultValue(DEFAULT_SET)
            setOnPreferenceChangeListener { _, newValue ->
                pref.mirror(key, newValue)
                true
            }
        },
        ListPreference(context).apply {
            key = PREF_DARK_MODE
            title = "深色模式"
            summary = "%s"
            entries = arrayOf("跟随 Mihon", "始终开启", "始终关闭")
            entryValues = arrayOf(DARK_APP, DARK_ALWAYS, DARK_NEVER)
            setDefaultValue(DARK_APP)
            setOnPreferenceChangeListener { _, newValue ->
                pref.mirror(key, newValue)
                Toast.makeText(context, "已加载章节需清除章节缓存后生效", Toast.LENGTH_LONG).show()
                true
            }
        },
        loadAllImages,
        autoBookmark,
        autoAddBookcase,
        SwitchPreferenceCompat(context).apply {
            key = PREF_DISPLAY_TRADITIONAL
            title = "显示繁体"
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, newValue ->
                pref.mirror(key, newValue)
                Toast.makeText(context, "已加载章节需清除章节缓存后生效", Toast.LENGTH_LONG).show()
                true
            }
        },
        EditTextPreference(context).apply {
            key = PREF_VERSION_CODE
            title = "客户端版本码"
            summary = pref.getString(PREF_VERSION_CODE, null) ?: "自动探测"
            dialogMessage = "App 请求的 App-Version-Code 头，填正整数；改动后下次版本校验会自动重新探测最新码并覆盖"
            setOnPreferenceChangeListener { _, newValue ->
                val code = (newValue as String).trim().toIntOrNull()
                if (code == null || code <= 0) {
                    Toast.makeText(context, "格式错误！请输入正整数", Toast.LENGTH_SHORT).show()
                    false
                } else {
                    pref.mirror(key, code.toString())
                    summary = code.toString()
                    true
                }
            }
        },
    )
}
