package com.abyss.plugin.linux.appearance

import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.abyss.plugin.linux.runtime.api.HostCallerTrust
import java.io.File

/**
 * N-APR-001 · 外观快照客户端（abyss-appearance-v1，插件侧）。
 *
 * 数据流（D-2 双通道的插件半边）：
 *  - `refresh(context)`：同步查询宿主 Provider → 先验宿主身份（authority 归属包
 *    == com.abyss.tools 且签名命中宿主发布者指纹，复用 [HostCallerTrust] 的
 *    常量与纪律，零新增信任锚）→ 契约 `parseAndValidate` → 三态更新
 *    （ARC-007：Loading / Error / Data，加载中绝不显示假数据）；
 *  - 首帧无闪烁：上次验签通过的快照缓存在私有 `filesDir/appearance_cache.json`
 *    （仅内容快照，无 URI / 位图），冷启动先吃缓存再被 Provider 结果覆盖；
 *  - 实时刷新：首次 refresh 注册 [ContentObserver]（宿主设置变更 → notifyChange
 *    → 重查重组，进程级单例观察者随进程存活）。
 *
 * 失败即回退：任一环节失败 → [AppearanceUiState.Error]（人话错误码），
 * 主题侧稳定落 BASE 冻结色板（`AbyssAppearanceTheme`），绝不静默当作成功。
 */
class AppearanceClient {

    /** 外观状态（组合期读取 —— 变化即重组整棵主题树）。 */
    var state: AppearanceUiState by mutableStateOf(AppearanceUiState.Loading)
        private set

    /** 缓存快照的明暗态（无任何数据时的 BASE 回退依据；深渊原始观感深色优先）。 */
    var cachedDarkTheme: Boolean? = null
        private set

    private var observerRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 同步刷新（Activity onCreate/onStart、ContentObserver 回调）。主线程调用。 */
    fun refresh(context: Context) {
        registerObserverOnce(context)
        val appContext = context.applicationContext
        val result = queryAndValidate(appContext)
        when (result) {
            is AppearanceQueryResult.Data -> {
                state = AppearanceUiState.Data(result.snapshot)
                cachedDarkTheme = result.snapshot.darkTheme
                writeCache(appContext, result.payload)
            }
            is AppearanceQueryResult.Error -> {
                // 缓存仍新鲜（TTL 内 + revision 可校验）→ 允许沿用到本次失败结束
                //（宿主瞬断 / 装配竞态的诚实降级），否则显式 Error。
                val cached = readCache(appContext)
                if (cached != null) {
                    state = AppearanceUiState.Data(cached)
                    cachedDarkTheme = cached.darkTheme
                } else {
                    state = AppearanceUiState.Error(result.code.wire, result.message)
                }
            }
        }
    }

    private fun registerObserverOnce(context: Context) {
        if (observerRegistered) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                refresh(context.applicationContext)
            }
        }
        // 理由注释：宿主设置变更 → notifyChange → 这里重查（FR-006 实时刷新）；
        // observer 随进程级单例存活，注销时机 = 进程死亡，无泄漏面。
        context.contentResolver.registerContentObserver(
            android.net.Uri.parse(AppearanceContract.URI),
            false,
            observer,
        )
        observerRegistered = true
    }

    private fun queryAndValidate(context: Context): AppearanceQueryResult {
        // 1) 宿主身份：authority 归属包必须恰为宿主（伪装 Provider 一律不信）。
        val provider = context.packageManager.resolveContentProvider(
            AppearanceContract.AUTHORITY,
            0,
        )
        if (provider?.packageName != AppearanceContract.HOST_PACKAGE) {
            return AppearanceQueryResult.Error(
                AppearanceErrorCode.UNAVAILABLE,
                "宿主外观 Provider 不可用（未安装宿主或版本过旧）",
            )
        }
        // 2) 宿主签名：发布者指纹钉死（与 AIDL 桥 HostCallerTrust 同一常量）。
        val trusted = try {
            val info = context.packageManager.getPackageInfo(
                AppearanceContract.HOST_PACKAGE,
                PackageManager.GET_SIGNATURES,
            )
            val signatures = info.signatures
            if (signatures.isNullOrEmpty()) {
                false
            } else {
                signatures.any { signature ->
                    HostCallerTrust.sha256Hex(signature.toByteArray()) == HostCallerTrust.HOST_PUBLISHER_SHA256
                }
            }
        } catch (t: Throwable) {
            // 理由注释：查不到宿主包（未安装 / 进程竞态）= 无法建立信任锚，fail-closed。
            false
        }
        if (!trusted) {
            return AppearanceQueryResult.Error(
                AppearanceErrorCode.HOST_SIGNER,
                "宿主签名校验失败（authority 归属非深渊工具发布者）",
            )
        }
        // 3) 查询 + 契约校验。
        val payload = try {
            val cursor = context.contentResolver.query(
                android.net.Uri.parse(AppearanceContract.URI),
                null,
                null,
                null,
                null,
            )
            if (cursor == null) {
                return AppearanceQueryResult.Error(
                    AppearanceErrorCode.UNAVAILABLE,
                    "宿主 Provider 返回空游标",
                )
            }
            cursor.use { c ->
                if (!c.moveToFirst()) {
                    return AppearanceQueryResult.Error(
                        AppearanceErrorCode.UNAVAILABLE,
                        "宿主 Provider 无快照行",
                    )
                }
                val jsonIndex = c.getColumnIndex("json")
                if (jsonIndex < 0 || c.isNull(jsonIndex)) {
                    return AppearanceQueryResult.Error(
                        AppearanceErrorCode.UNAVAILABLE,
                        "宿主 Provider 载荷列缺失",
                    )
                }
                c.getString(jsonIndex) ?: ""
            }
        } catch (t: Throwable) {
            // 理由注释：SecurityException（白名单拒收）/ 远端异常一律走人话错误码，
            // 绝不让跨进程查询成为崩溃源。
            return AppearanceQueryResult.Error(
                AppearanceErrorCode.UNAVAILABLE,
                "外观快照查询失败：${t.message ?: t.javaClass.simpleName}",
            )
        }
        if (payload.isEmpty()) {
            return AppearanceQueryResult.Error(
                AppearanceErrorCode.UNAVAILABLE,
                "宿主尚未发布外观快照（装配竞态）",
            )
        }
        return when (val parsed = AppearanceContract.parseAndValidate(
            payload,
            System.currentTimeMillis(),
            MIN_HOST_VERSION_CODE,
        )) {
            is AppearanceParseResult.Ok -> AppearanceQueryResult.Data(parsed.snapshot, payload)
            is AppearanceParseResult.Err -> AppearanceQueryResult.Error(parsed.code, parsed.message)
        }
    }

    private fun writeCache(context: Context, payload: String) {
        // 理由注释：缓存写入失败不影响本帧渲染（下次 refresh 重建），吞掉 IO 异常。
        try {
            File(context.filesDir, CACHE_FILE).writeText(payload, Charsets.UTF_8)
        } catch (t: Throwable) {
            // 缓存缺失只损失首帧命中，不构成错误态。
        }
    }

    private fun readCache(context: Context): AppearanceSnapshot? {
        return try {
            val file = File(context.filesDir, CACHE_FILE)
            if (!file.isFile) return null
            val payload = file.readText(Charsets.UTF_8)
            when (val parsed = AppearanceContract.parseAndValidate(
                payload,
                System.currentTimeMillis(),
                MIN_HOST_VERSION_CODE,
            )) {
                is AppearanceParseResult.Ok -> parsed.snapshot
                is AppearanceParseResult.Err -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    companion object {
        /** 外观链所需最低宿主 versionCode（v0.12.156 = Provider 首版）。 */
        const val MIN_HOST_VERSION_CODE: Int = 325

        private const val CACHE_FILE = "appearance_cache.json"
    }
}

/** ARC-007 三态：Loading / Error / Data（加载中禁止显示假数据）。 */
sealed interface AppearanceUiState {
    data object Loading : AppearanceUiState

    data class Error(val code: String, val message: String) : AppearanceUiState

    data class Data(val snapshot: AppearanceSnapshot) : AppearanceUiState
}

/** 查询内部结果（Data 携带原始载荷用于缓存）。 */
private sealed interface AppearanceQueryResult {
    data class Data(val snapshot: AppearanceSnapshot, val payload: String) : AppearanceQueryResult

    data class Error(val code: AppearanceErrorCode, val message: String) : AppearanceQueryResult
}

/** 进程级单例（拦截页与应急悬浮窗共用同一快照与观察者）。 */
object AppearanceClientHub {
    val shared: AppearanceClient = AppearanceClient()
}
