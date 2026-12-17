package com.haodaer.cinema

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * User-facing Chinese diagnosis for an SMB failure.
 * [main] is the human explanation + concrete next step; [raw] keeps the
 * original status/exception text for troubleshooting (UI shows it small).
 */
data class SmbErrorInfo(val main: String, val raw: String?)

/** Which phase of an SMB connection failed (see SmbNet.openShareParams). */
enum class SmbStage { TCP, AUTH, SHARE }

/** IOException whose message is already a Chinese diagnosis; [info] carries the split main/raw. */
class SmbConnectException(val stage: SmbStage, val info: SmbErrorInfo, cause: Throwable?) :
    IOException(info.main, cause)

/**
 * Single translation layer for every SMB error the user can see
 * (network browser + source scan). Never let a bare NTSTATUS code reach the UI.
 */
object SmbErrors {

    // v1.13 (r23 C2): [userName] is the account the attempt used
    // (blank = guest). Wording only — the SMB read chain is untouched.
    fun info(
        e: Throwable, shareName: String? = null, stage: SmbStage? = null,
        userName: String? = null
    ): SmbErrorInfo {
        // Already diagnosed upstream (staged connect) — pass through untouched.
        var t: Throwable? = e
        while (t != null) {
            if (t is SmbConnectException) return t.info
            t = t.cause
        }
        val chain = generateSequence(e) { it.cause }.take(8).toList()
        val raw = chain.mapNotNull { it.message?.takeIf { m -> m.isNotBlank() } }
            .firstOrNull { it.contains("STATUS_", ignoreCase = true) || it.contains("0x", ignoreCase = true) }
            ?: chain.mapNotNull { it.message?.takeIf { m -> m.isNotBlank() } }.lastOrNull()
        val text = chain.joinToString(" | ") { c ->
            (c.message ?: "") + " " + c.javaClass.name
        }.lowercase()
        val effStage = stage

        fun has(vararg keys: String) = keys.any { text.contains(it) }
        fun anyOf(vararg classes: Class<*>) = chain.any { c -> classes.any { it.isInstance(c) } }

        val main = when {
            // v0.14.6: transient connect contention (see isContention).
            // Checked FIRST so an interrupted, credit-starved connect
            // can never fall through to the AUTH-stage fallback below
            // that tells the user to re-check their password — the
            // credentials were never even judged.
            isContention(e) ->
                "连接被打断了：同一时间连这台服务器的请求太多（海报加载、浏览、播放同时抢连接），这次没接上。这不是账号密码的问题，不用改任何设置，稍等片刻重新点开就会自动重试，一般自己就好了。"
            // Share does not exist. When auth already passed (SHARE stage), say so plainly:
            // the credentials are fine, only the share name is wrong.
            has("bad_network_name", "c00000cc") -> {
                val sharePart = if (!shareName.isNullOrBlank())
                    "服务器连上了，但没有叫『$shareName』的共享。注意：root 这类通常是账号名，不是共享名——请填设备上共享文件夹的名字（在 NAS/路由器的共享设置里能看到）。"
                else
                    "服务器连上了，但没有叫这个名字的共享。共享名要填设备上共享文件夹的名字（在 NAS/路由器的共享设置里能看到），不是账号名（如 root）。"
                if (effStage == SmbStage.SHARE) "账号密码是对的，只差共享名。\n$sharePart" else sharePart
            }
            // Bad credentials.
            has("logon_failure", "c000006d", "authenticationfailed", "logon failure") ->
                "账号或密码不对，服务器拒绝登录。请检查用户名和密码（注意大小写），并确认这个账号在设备上存在、没有被禁用。"
            // Authenticated (or not) but not allowed on this share.
            has("access_denied", "c0000022") ->
                // v1.13 (r23 C2): guest + access_denied is exactly the
                // Win11 24H2+ shape — Pro/Enterprise/Education block
                // guest fallback and require signing, so an empty
                // account can never get in; point at a real Windows
                // account instead of only "check the password".
                if (userName.isNullOrBlank())
                    "服务器拒绝了访客访问（这次没填账号，是以访客身份连的）。如果对方是 Windows 11 24H2 或更新的电脑：新版系统默认封堵访客、要求签名，空账号连不上——请填那台电脑真实的 Windows 账号和密码再连。如果对方是 NAS/路由器，请检查共享设置里是否允许访客访问，或同样填一个有权限的账号。"
                else
                    "账号或密码不对，或者该账号无权访问这个共享。请检查账号密码，并到设备的共享设置里确认已给这个账号开了访问权限。"
            // Protocol mismatch: device speaks only SMB1, or SMB2/3 disabled.
            has("not_supported", "c00000bb", "negotiat", "dialect", "smb1") ->
                "设备的 SMB 协议不兼容：它可能只支持 SMB1，或没有开启 SMB2/3。请去设备的共享/SMB 设置里开启 SMB2/3（或把最低 SMB 版本调到 SMB2）后再试。"
            // Could not reach the server at all.
            anyOf(SocketTimeoutException::class.java) || has("timed out", "timeout") ->
                "连接超时，找不到服务器。请检查：① 服务器地址是否写对；② 手机和设备是否在同一个局域网（连同一个 WiFi）；③ 设备的 SMB 服务是否已开启。"
            anyOf(ConnectException::class.java) || has("connection refused", "econnrefused") ->
                "服务器拒绝了连接，445 端口像是没开。请确认设备的 SMB / 文件共享服务已经开启。"
            anyOf(UnknownHostException::class.java, NoRouteToHostException::class.java) ||
                has("unknownhost", "no route to host", "enetunreach", "network is unreachable") ->
                "找不到这台服务器。请检查 IP 地址是否写对，以及手机和设备是否在同一个局域网。"
            effStage == SmbStage.TCP ->
                "连不上这台服务器。请检查 IP 地址是否写对、手机和设备是否在同一个局域网、设备的 SMB 服务是否已开启。"
            effStage == SmbStage.AUTH ->
                "服务器有响应，但登录没成功。可能是账号密码不对，或设备的 SMB 协议不兼容（只支持 SMB1）。请先核对账号密码，再检查设备里的 SMB 设置。"
            else ->
                "SMB 连接失败，暂时判断不出具体原因。可以先检查服务器地址、共享名、账号密码，以及设备上的共享设置。"
        }
        return SmbErrorInfo(main, raw)
    }

    /**
     * True when the failure is the server REJECTING the login
     * itself (bad user/password) — as opposed to a wrong share
     * name (tree connect happens after a successful login, so a
     * staged SHARE failure proves the credentials were fine) or a
     * network problem. Used by the credential-reuse store to forget
     * stored passwords the server no longer accepts.
     */
    /**
     * v0.14.6: true when the failure is transient connect CONTENTION
     * — the attempt was interrupted while smbj waited for session
     * credits because poster prefetch, browsing and playback were
     * all handshaking with the same host at once (field evidence,
     * 0.14.4 log: bare `java.lang.InterruptedException`, and "Got
     * interrupted waiting for 1 to be available. Credits available
     * at this moment: 1"). The server never judged the credentials,
     * so this must never be filed as an AUTH failure.
     */
    fun isContention(e: Throwable): Boolean {
        val chain = generateSequence(e) { it.cause }.take(8).toList()
        if (chain.any { it is InterruptedException }) return true
        val text = chain.joinToString(" | ") { c ->
            (c.message ?: "") + " " + c.javaClass.name
        }.lowercase()
        return text.contains("interrupted") || text.contains("credits available")
    }

    fun isAuthRejection(e: Throwable): Boolean {
        if (isContention(e)) return false
        val chain = generateSequence(e) { it.cause }.take(8).toList()
        if (chain.filterIsInstance<SmbConnectException>().any { it.stage == SmbStage.SHARE }) {
            return false
        }
        val text = chain.joinToString(" | ") { c ->
            (c.message ?: "") + " " + c.javaClass.name
        }.lowercase()
        return text.contains("logon_failure") || text.contains("c000006d") ||
            text.contains("logon failure") || text.contains("authenticationfailed")
    }

    /** One-string form for places that show a single line/block of text (scan error summary). */
    fun display(
        e: Throwable, shareName: String? = null, stage: SmbStage? = null,
        userName: String? = null
    ): String {
        val i = info(e, shareName, stage, userName)
        return if (i.raw.isNullOrBlank()) i.main else i.main + "\n（原始信息：" + i.raw + "）"
    }
}
