package com.firefly.tv.smb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.SocketException
import java.util.concurrent.TimeoutException

/**
 * 「会话已经没了」判定的回归测试。
 *
 * 这条判据决定 [SmbStore] 要不要丢掉连接再试一次：判错成「没了」会把正常连接关掉，
 * 判错成「还在」则表现成「电视再也连不上 NAS，只能重启应用」。
 *
 * 注意这里刻意用**自定义异常 + 零参 getStatus()** 复现 smbj 的形状，而不是依赖
 * smbj 的真实类：真实 `SMBApiException` 的构造参数依赖协议内部类型，
 * 而这里要钉的是「怎么读状态」这件事本身。
 */
class SmbStoreTest {

    /** 模拟 smbj 的 `SMBApiException`：状态由零参 `getStatus()` 返回。 */
    class StatusException(private val status: String) : Exception("SMB API failed") {
        fun getStatus(): String = status
    }

    /** 同名方法但带参数：必须被忽略，否则会把「别的状态」误当成会话失效。 */
    class StatusWithArgException(private val status: String) : Exception("SMB API failed") {
        @Suppress("unused", "UNUSED_PARAMETER")
        fun getStatus(code: Int): String = status
    }

    @Test
    fun `会话或文件已失效的状态码都要重连`() {
        for (status in listOf(
            "STATUS_FILE_CLOSED",
            "STATUS_USER_SESSION_DELETED",
            "STATUS_NETWORK_SESSION_EXPIRED",
            "STATUS_CONNECTION_DISCONNECTED",
            "STATUS_CONNECTION_RESET",
            "STATUS_INSUFFICIENT_RESOURCES",
        )) {
            assertTrue("$status 应该判成会话没了", SmbStore.isSessionGone(StatusException(status)))
        }
    }

    @Test
    fun `权限不足与路径不存在不要重连`() {
        // 重连也救不了这两类错误，反而会把正在播放的连接一起废掉
        assertFalse(SmbStore.isSessionGone(StatusException("STATUS_OBJECT_NAME_NOT_FOUND")))
        assertFalse(SmbStore.isSessionGone(StatusException("STATUS_ACCESS_DENIED")))
        assertFalse(SmbStore.isSessionGone(StatusException("STATUS_LOGON_FAILURE")))
    }

    @Test
    fun `带参数的 getStatus 不算状态接口`() {
        // 只有零参 getStatus() 才是 smbj 的「当前状态」；带参的是别的方法，
        // 读它会把无关的值当成状态，导致误重连。
        assertFalse(SmbStore.isSessionGone(StatusWithArgException("STATUS_FILE_CLOSED")))
    }

    @Test
    fun `断链类异常按类型直接判会话没了`() {
        assertTrue(SmbStore.isSessionGone(SocketException("Connection reset by peer")))
        assertTrue(SmbStore.isSessionGone(EOFException("unexpected end of stream")))
        assertTrue(SmbStore.isSessionGone(TimeoutException("request timed out")))
        assertTrue(SmbStore.isSessionGone(InterruptedIOException("interrupted")))
        // 普通业务异常不能算
        assertFalse(SmbStore.isSessionGone(IllegalStateException("还没有开始播放")))
    }

    @Test
    fun `嵌套在 cause 链里的失效异常也能认出来`() {
        val wrapped = RuntimeException(
            "SMBRuntimeException",
            IllegalStateException("outer", EOFException("socket closed")),
        )
        assertTrue(SmbStore.isSessionGone(wrapped))

        val wrappedStatus = RuntimeException(
            "列目录失败",
            StatusException("STATUS_USER_SESSION_DELETED"),
        )
        assertTrue(SmbStore.isSessionGone(wrappedStatus))

        val harmless = RuntimeException("播放器出错", IllegalStateException("decoder init failed"))
        assertFalse(SmbStore.isSessionGone(harmless))
    }
}
